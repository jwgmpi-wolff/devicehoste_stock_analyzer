package com.wolffentp.stockanalyzer.data

import com.wolffentp.stockanalyzer.domain.Candle
import com.wolffentp.stockanalyzer.domain.MarketSnapshot
import com.wolffentp.stockanalyzer.domain.NewsSentimentBatch
import com.wolffentp.stockanalyzer.domain.TimestampedSentiment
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
}
