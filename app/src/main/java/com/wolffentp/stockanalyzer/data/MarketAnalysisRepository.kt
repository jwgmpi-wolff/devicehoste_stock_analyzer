package com.wolffentp.stockanalyzer.data

import com.wolffentp.stockanalyzer.domain.AnalysisResult
import com.wolffentp.stockanalyzer.domain.Horizon
import com.wolffentp.stockanalyzer.domain.MarketSnapshot
import com.wolffentp.stockanalyzer.domain.StockMovementAnalyzer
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
    suspend fun analyze(symbol: String, horizon: Horizon): AnalysisResult = coroutineScope {
        val normalized = symbol.trim().uppercase()
        require(SYMBOL.matches(normalized)) { "Symbol must contain 1-10 letters, digits, dot, or hyphen." }
        val quoteRequest = async { provider.getQuote(normalized) }
        val candleRequest = async {
            provider.getIntradayCandles(
                normalized,
                intervalMinutes = horizon.candleIntervalMinutes,
                rangeMinutes = horizon.rangeMinutes,
            )
        }
        val newsRequest = async { runCatching { provider.getNewsOrSentiment(normalized) } }
        val quote = quoteRequest.await()
        val series = candleRequest.await()
        val newsResult = newsRequest.await()
        val snapshot = MarketSnapshot(
            normalized,
            series.provider,
            series.retrievedAt,
            series.intervalMinutes,
            quote,
            series.candles,
            news = newsResult.getOrNull(),
            newsWarning = newsResult.exceptionOrNull()?.message,
            dataWarning = series.dataWarning,
        )
        withContext(Dispatchers.IO) { history?.save(snapshot) }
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