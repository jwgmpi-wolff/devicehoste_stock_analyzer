package com.wolffentp.stockanalyzer.data

import com.wolffentp.stockanalyzer.domain.AnalysisResult
import com.wolffentp.stockanalyzer.domain.Horizon
import com.wolffentp.stockanalyzer.domain.MarketSnapshot
import com.wolffentp.stockanalyzer.domain.StockMovementAnalyzer
import com.wolffentp.stockanalyzer.domain.Recommendation
import java.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MarketAnalysisRepository(
    private val provider: MarketDataProvider,
    private val analyzer: StockMovementAnalyzer = StockMovementAnalyzer(),
    private val clock: () -> Instant = Instant::now,
    private val history: MarketHistoryStore? = null,
) {
    suspend fun analyze(symbol: String, horizon: Horizon): AnalysisResult {
        val normalized = symbol.trim().uppercase()
        require(SYMBOL.matches(normalized)) { "Symbol must contain 1-10 letters, digits, dot, or hyphen." }
        val result = try { analyzeLive(normalized, horizon) }
        catch (error: MarketDataException) {
            return savedAnalysis(normalized, horizon, error.message ?: "Provider request failed.") ?: throw error
        }
        if (result.recommendation == Recommendation.UNAVAILABLE) {
            savedAnalysis(normalized, horizon, result.warnings.joinToString(" "))?.let { return it }
        }
        return result.copy(historySummary = withContext(Dispatchers.IO) {
            history?.describe(normalized, provider.displayName) ?: "History collection is not configured."
        })
    }

    private suspend fun savedAnalysis(symbol: String, horizon: Horizon, reason: String): AnalysisResult? =
        withContext(Dispatchers.IO) { history?.analyzeSaved(symbol, provider.displayName, horizon, analyzer, clock(), reason) }

    private suspend fun analyzeLive(symbol: String, horizon: Horizon): AnalysisResult = coroutineScope {
        val normalized = symbol.trim().uppercase()
        require(SYMBOL.matches(normalized)) { "Symbol must contain 1-10 letters, digits, dot, or hyphen." }
        val quoteRequest = async {
            try { Result.success(provider.getQuote(normalized)) }
            catch (error: MarketDataException) { if (history == null) throw error else Result.failure(error) }
        }
        val candleRequest = async {
            provider.getIntradayCandles(
                normalized,
                intervalMinutes = horizon.candleIntervalMinutes,
                rangeMinutes = horizon.rangeMinutes,
            )
        }
        val newsRequest = async { runCatching { provider.getNewsOrSentiment(normalized) } }
        val quoteResult = quoteRequest.await()
        val series = candleRequest.await()
        val newsResult = newsRequest.await()
        val snapshot = MarketSnapshot(
            normalized,
            series.provider,
            series.retrievedAt,
            series.intervalMinutes,
            quoteResult.getOrNull(),
            series.candles,
            news = newsResult.getOrNull(),
            newsWarning = newsResult.exceptionOrNull()?.message,
            dataWarning = listOfNotNull(series.dataWarning, quoteResult.exceptionOrNull()?.let { "Live quote unavailable: ${it.message}" })
                .takeIf { it.isNotEmpty() }?.joinToString(" "),
        )
        withContext(Dispatchers.IO) { history?.save(snapshot) }
        quoteResult.getOrThrow()
        analyzer.analyze(snapshot, horizon, clock())
    }

    suspend fun backfill(symbol: String): String? {
        require(SYMBOL.matches(symbol)) { "Unsupported history symbol." }
        val series = provider.getIntradayCandles(symbol, 1_440, Horizon.ONE_DAY.rangeMinutes)
        withContext(Dispatchers.IO) {
            history?.save(MarketSnapshot(symbol, series.provider, series.retrievedAt, 1_440, null, series.candles,
                dataWarning = series.dataWarning))
        }
        return try {
            val news = provider.getNewsOrSentiment(symbol)
            withContext(Dispatchers.IO) {
                history?.save(MarketSnapshot(symbol, series.provider, clock(), 1_440, null, emptyList(), news))
            }
            listOfNotNull(series.dataWarning,
                if (news == null) "Daily prices saved; provider supplied no event coverage." else null)
                .takeIf { it.isNotEmpty() }?.joinToString(" ")
        } catch (error: MarketDataException) {
            listOfNotNull(series.dataWarning,
                "Daily prices saved; event coverage is incomplete. ${error.message} No historical events were invented.").joinToString(" ")
        }
    }

    private companion object { val SYMBOL = Regex("^[A-Z0-9.-]{1,10}$") }
}