package com.wolffentp.stockanalyzer.data

import com.wolffentp.stockanalyzer.domain.Candle
import com.wolffentp.stockanalyzer.domain.MarketSnapshot
import com.wolffentp.stockanalyzer.domain.NewsSentimentBatch
import com.wolffentp.stockanalyzer.domain.TimestampedSentiment
import com.wolffentp.stockanalyzer.domain.Horizon
import com.wolffentp.stockanalyzer.domain.StockMovementAnalyzer
import com.wolffentp.stockanalyzer.domain.TraderAdvicePolicy
import com.wolffentp.stockanalyzer.domain.TraderProfile
import java.io.ByteArrayOutputStream
import java.time.Instant
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MarketHistoryStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = Instant.parse("2025-01-02T15:00:00Z")

    @Test
    fun historyPersistsDeduplicatesAndExcludesPartialBars() {
        val file = temporary.newFile()
        val history = MarketHistoryStore(file)
        val candle = Candle(now.minusSeconds(60), 100.0, 102.0, 99.0, 101.0, 1000)
        val event = TimestampedSentiment(0.0, "Test source", now.minusSeconds(3600),
            "Test event", "https://example.com/event?tracking=value", "Test")
        val snapshot = MarketSnapshot("TEST", "Test fixture", now, 1, null,
            listOf(candle, candle.copy(timestamp = now)),
            NewsSentimentBatch("Test fixture", now, listOf(event, event.copy(publishedAt = now.plusSeconds(60)))))
        history.save(snapshot)
        history.save(snapshot.copy(retrievedAt = now.plusSeconds(10), candles = listOf(candle.copy(close = 100.5))))
        val exported = ByteArrayOutputStream()
        MarketHistoryStore(file).export(exported)
        val rows = exported.toString("UTF-8").lineSequence().filter { it.isNotBlank() }
            .map { Json.decodeFromString<HistoryEntry>(it) }.toList()
        assertEquals(2, rows.size)
        assertEquals(101.0, rows.first().close!!, 0.0)
        assertEquals(now.toString(), rows.last().availableAt)
        assertEquals("https://example.com/event", rows.last().url)
        assertTrue(history.context("TEST", 1, now).contains("101.0"))
        assertEquals("", history.context("TEST", 1440, now))
    }

    @Test(expected = IllegalStateException::class)
    fun emptyHistoryDoesNotExportFakeData() {
        MarketHistoryStore(temporary.root.resolve("missing.jsonl")).export(ByteArrayOutputStream())
    }

    @Test
    fun savedHistoryUsesLatestSupportedContinuousBlockWithoutMixingProviders() {
        val history = MarketHistoryStore(temporary.newFile())
        val old = now.minusSeconds(2 * 86400)
        val candles = (0 until 30).map { index ->
            Candle(old.minusSeconds((30L - index) * 60), 100.0 + index, 101.0 + index, 99.0 + index, 100.0 + index, 1000)
        }
        history.save(MarketSnapshot("TEST", "Test fixture", old, 1, null, candles))
        history.save(MarketSnapshot("TEST", "Test fixture", now, 1, null,
            candles.takeLast(3).mapIndexed { index, candle -> candle.copy(timestamp = now.minusSeconds((3L - index) * 60)) }))
        history.save(MarketSnapshot("TEST", "Other fixture", now, 1, null,
            candles.map { it.copy(open = 999.0, high = 1000.0, low = 998.0, close = 999.0) }))
        val result = history.analyzeSaved("TEST", "Test fixture", Horizon.TEN, StockMovementAnalyzer(), now, "Live quote stale")!!
        assertEquals(old, result.historicalAsOf)
        assertEquals(129.0, result.quote!!.price, 0.0)
        assertNotNull(result.projectedPriceRange)
        assertTrue(result.sourceAgeMinutes!! > 2880)
        assertTrue(result.warnings.any { it.contains("Live quote stale") })
        assertTrue(TraderAdvicePolicy.evaluate(result, TraderProfile.DAY_TRADER, now).summary.startsWith("Historical:"))
        assertTrue(result.historySummary.contains("33 one-minute bars"))
        assertFalse(history.context("TEST", 1, now, "Test fixture").contains("999.0"))
        assertNull(history.analyzeSaved("TEST", "Missing provider", Horizon.TEN, StockMovementAnalyzer(), now, "No live source"))
        assertNull(history.analyzeSaved("TEST", "Test fixture", Horizon.ONE_DAY, StockMovementAnalyzer(), now, "Wrong interval"))
        val exported = ByteArrayOutputStream()
        history.export(exported)
        assertEquals(63, exported.toString("UTF-8").lineSequence().count { it.isNotBlank() })
        assertFalse(exported.toString("UTF-8").contains("historicalAsOf"))
    }

    @Test
    fun missingOrInsufficientHistoryDoesNotInventAProjection() {
        val history = MarketHistoryStore(temporary.newFile())
        assertNull(history.analyzeSaved("TEST", "Test", Horizon.TEN, StockMovementAnalyzer(), now, "Unavailable"))
        history.save(MarketSnapshot("TEST", "Test", now, 1, null,
            listOf(Candle(now.minusSeconds(60), 100.0, 101.0, 99.0, 100.0, 1000))))
        assertNull(history.analyzeSaved("TEST", "Test", Horizon.TEN, StockMovementAnalyzer(), now, "Unavailable"))
    }
}
