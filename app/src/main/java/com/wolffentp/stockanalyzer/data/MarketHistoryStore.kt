package com.wolffentp.stockanalyzer.data

import com.wolffentp.stockanalyzer.domain.MarketSnapshot
import com.wolffentp.stockanalyzer.domain.AnalysisResult
import com.wolffentp.stockanalyzer.domain.Candle
import com.wolffentp.stockanalyzer.domain.Horizon
import com.wolffentp.stockanalyzer.domain.Quote
import com.wolffentp.stockanalyzer.domain.Recommendation
import com.wolffentp.stockanalyzer.domain.StockMovementAnalyzer
import java.io.File
import java.io.OutputStream
import java.net.URI
import java.net.URISyntaxException
import java.time.Instant
import java.time.Duration
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class HistoryEntry(
    val schemaVersion: Int = 1,
    val kind: String,
    val symbol: String,
    val provider: String,
    val timestamp: String,
    val availableAt: String,
    val collectedAt: String,
    val intervalMinutes: Int = 0,
    val open: Double? = null,
    val high: Double? = null,
    val low: Double? = null,
    val close: Double? = null,
    val volume: Long? = null,
    val headline: String? = null,
    val source: String? = null,
    val url: String? = null,
    val coverageWarning: String? = null,
) {
    val key: List<Any?> get() = listOf(kind, symbol, provider, intervalMinutes, timestamp, source, headline)
}

class MarketHistoryStore(private val file: File) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Synchronized
    fun save(snapshot: MarketSnapshot) {
        val collectedAt = snapshot.retrievedAt
        val entries = snapshot.candles
            .filter { it.timestamp.plusSeconds(snapshot.intervalMinutes * 60L) <= collectedAt }
            .map { candle ->
                require(listOf(candle.open, candle.high, candle.low, candle.close).all { it.isFinite() && it > 0 } &&
                    candle.low <= minOf(candle.open, candle.close) && candle.high >= maxOf(candle.open, candle.close) &&
                    (candle.volume == null || candle.volume >= 0)) { "Invalid history candle" }
                HistoryEntry(
                    kind = "candle", symbol = snapshot.symbol, provider = snapshot.provider,
                    timestamp = candle.timestamp.toString(),
                    availableAt = candle.timestamp.plusSeconds(snapshot.intervalMinutes * 60L).toString(),
                    collectedAt = collectedAt.toString(), intervalMinutes = snapshot.intervalMinutes,
                    open = candle.open, high = candle.high, low = candle.low, close = candle.close, volume = candle.volume,
                    coverageWarning = snapshot.dataWarning,
                )
            } + snapshot.news?.let { news ->
                news.items.filter { it.publishedAt <= news.retrievedAt }.map { event ->
                    HistoryEntry(
                        kind = "event", symbol = snapshot.symbol, provider = news.provider,
                        timestamp = event.publishedAt.toString(), availableAt = news.retrievedAt.toString(),
                        collectedAt = news.retrievedAt.toString(), headline = event.headline, source = event.source,
                        url = publicUrl(event.url),
                    )
                }
            }.orEmpty()
        val keys = read().map { it.key }.toHashSet()
        val added = entries.filter { keys.add(it.key) }
        file.parentFile?.mkdirs()
        file.appendText(added.joinToString("") { json.encodeToString(it) + "\n" })
    }

    @Synchronized
    fun export(output: OutputStream) {
        check(file.exists() && file.length() > 0) { "No saved history. Refresh or backfill first." }
        file.inputStream().use { it.copyTo(output) }
    }

    @Synchronized
    fun context(symbol: String, intervalMinutes: Int, now: Instant, provider: String? = null): String =
        read().filter { it.symbol == symbol && it.kind == "candle" && it.intervalMinutes == intervalMinutes &&
            (provider == null || it.provider == provider) && Instant.parse(it.availableAt) <= now }
            .sortedBy { it.timestamp }.takeLast(30).joinToString("\n") { json.encodeToString(it) }

    @Synchronized
    fun describe(symbol: String, provider: String): String {
        val candles = read().filter { it.kind == "candle" && it.symbol == symbol && it.provider == provider }
        val first = candles.minOfOrNull { Instant.parse(it.timestamp) }
        val last = candles.maxOfOrNull { Instant.parse(it.timestamp) }
        return "Saved price history: $symbol ($provider)\n" +
            "${candles.count { it.intervalMinutes == 1 }} one-minute bars; ${candles.count { it.intervalMinutes == 1440 }} daily bars.\n" +
            "Source coverage: ${first ?: "none"} to ${last ?: "none"}.\n" +
            "Completed OHLCV is retained for export and local training. Dataset readiness still requires sufficient consecutive samples and future labels. Refresh/backfill collects more; model predictions are not training labels."
    }

    @Synchronized
    fun analyzeSaved(symbol: String, provider: String, horizon: Horizon, analyzer: StockMovementAnalyzer,
        now: Instant, liveLimitation: String): AnalysisResult? {
        val records = read().filter { it.kind == "candle" && it.symbol == symbol && it.provider == provider &&
            it.intervalMinutes == horizon.candleIntervalMinutes && Instant.parse(it.availableAt) <= now &&
            Instant.parse(it.collectedAt) <= now }.sortedBy { Instant.parse(it.timestamp) }
        val groups = mutableListOf<MutableList<HistoryEntry>>()
        for (entry in records) {
            if (groups.isEmpty() || (!horizon.isDaily &&
                Duration.between(Instant.parse(groups.last().last().timestamp), Instant.parse(entry.timestamp)) != Duration.ofMinutes(1))) {
                groups.add(mutableListOf())
            }
            groups.last().add(entry)
        }
        for (group in groups.asReversed()) {
            if (group.size < horizon.periods + 1) continue
            val last = group.last()
            val asOf = group.maxOf { Instant.parse(it.availableAt) }
            val candles = group.map { Candle(Instant.parse(it.timestamp), requireNotNull(it.open), requireNotNull(it.high),
                requireNotNull(it.low), requireNotNull(it.close), it.volume) }
            val snapshot = MarketSnapshot(symbol, provider, group.maxOf { Instant.parse(it.collectedAt) },
                horizon.candleIntervalMinutes, Quote(symbol, requireNotNull(last.close), asOf, provider), candles,
                dataWarning = group.mapNotNull { it.coverageWarning }.distinct().takeIf { it.isNotEmpty() }?.joinToString(" "))
            val result = analyzer.analyze(snapshot, horizon, asOf)
            if (result.recommendation == Recommendation.UNAVAILABLE) continue
            val notice = "HISTORICAL analysis as of $asOf from ${group.size} saved completed bars. Not live advice or an executable price. The projected ${horizon.label} range is a scenario from that date, not a current price target."
            return result.copy(historicalAsOf = asOf, sourceAgeMinutes = Duration.between(result.lastDataTimestamp, now).toMinutes(),
                warnings = listOf("Live analysis unavailable: $liveLimitation", notice) + result.warnings,
                reason = "$notice ${result.reason}", historySummary = describe(symbol, provider))
        }
        return null
    }

    private fun read(): List<HistoryEntry> = if (!file.exists()) emptyList() else file.useLines { lines ->
        lines.map { json.decodeFromString<HistoryEntry>(it) }.toList()
    }

    private fun publicUrl(value: String?): String? {
        if (value == null) return null
        val uri = try { URI(value) } catch (_: URISyntaxException) { return null }
        return uri.takeIf { it.scheme == "https" && it.userInfo == null && it.host != null }?.let {
            URI(it.scheme, it.authority, it.path, null, null).toString()
        }
    }
}
