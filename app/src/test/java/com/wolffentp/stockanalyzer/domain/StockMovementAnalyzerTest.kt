package com.wolffentp.stockanalyzer.domain

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StockMovementAnalyzerTest {
    private val now = Instant.parse("2026-08-11T15:00:00Z")

    @Test
    fun staleDataNeverProducesDirectionalPrediction() {
        val result = StockMovementAnalyzer().analyze(snapshot(now.minusSeconds(3600)), Horizon.TEN, now)
        assertEquals(Direction.NEUTRAL_INSUFFICIENT_DATA, result.direction)
        assertEquals(Recommendation.UNAVAILABLE, result.recommendation)
        assertEquals(null, result.projectedPriceRange)
        assertEquals(0, result.confidence)
        assertTrue(result.warnings.any { it.contains("stale") })
    }

    @Test
    fun missingQuoteNeverProducesDirectionalPrediction() {
        val source = snapshot(now.minusSeconds(60)).copy(quote = null)
        val result = StockMovementAnalyzer().analyze(source, Horizon.TEN, now)
        assertEquals(Direction.NEUTRAL_INSUFFICIENT_DATA, result.direction)
        assertTrue(result.reason.startsWith("Insufficient live data"))
    }

    @Test
    fun risingTimestampedCandlesProduceExplainableResult() {
        val result = StockMovementAnalyzer().analyze(snapshot(now.minusSeconds(60)), Horizon.TEN, now)
        assertEquals(Direction.UP, result.direction)
        assertEquals(Recommendation.BUY, result.recommendation)
        assertTrue(result.projectedPriceRange!!.low < result.quote!!.price)
        assertTrue(result.projectedPriceRange!!.high > result.quote!!.price)
        assertTrue(result.confidence in 1..100)
        assertTrue(result.signals.any { it.name == "Momentum" && it.contribution != null })
    }

    @Test
    fun indicatorsDoNotInventUnavailableVolume() {
        assertEquals(null, Indicators.vwap(candles(now, includeVolume = false)))
        assertEquals(null, Indicators.relativeVolume(List(12) { null }, 10))
    }

    @Test
    fun indicatorCalculationsUseRetrievedValues() {
        assertEquals(4.0, Indicators.simpleMovingAverage(listOf(1.0, 2.0, 3.0, 4.0, 5.0), 3) ?: 0.0, 0.0001)
        assertEquals(100.0, Indicators.rsi((1..16).map(Int::toDouble)) ?: 0.0, 0.0001)
        assertTrue((Indicators.macd((1..30).map(Int::toDouble)) ?: 0.0) > 0.0)
    }

    @Test
    fun fallingTimestampedCandlesProduceExplainableDownResult() {
        val source = snapshot(now.minusSeconds(60))
        val falling = source.candles.mapIndexed { index, candle ->
            val close = 130.0 - index
            candle.copy(open = close + 0.2, high = close + 0.4, low = close - 0.4, close = close)
        }
        val result = StockMovementAnalyzer().analyze(source.copy(
            quote = source.quote?.copy(price = falling.last().close),
            candles = falling,
        ), Horizon.TEN, now)
        assertEquals(Direction.DOWN, result.direction)
        assertEquals(Recommendation.SELL, result.recommendation)
        assertTrue(result.projectedPriceRange!!.low < result.projectedPriceRange!!.high)
        assertTrue(result.reason.contains("weighted score"))
    }

    @Test
    fun flatValidatedCandlesProduceHoldWithProjectedRange() {
        val source = snapshot(now.minusSeconds(60))
        val flat = source.candles.map { candle ->
            candle.copy(open = 100.0, high = 100.1, low = 99.9, close = 100.0)
        }
        val result = StockMovementAnalyzer().analyze(
            source.copy(quote = source.quote?.copy(price = 100.0), candles = flat),
            Horizon.TEN,
            now,
        )

        assertEquals(Recommendation.HOLD, result.recommendation)
        assertEquals(Direction.NEUTRAL, result.direction)
        assertTrue(result.projectedPriceRange!!.low < 100.0)
        assertTrue(result.projectedPriceRange!!.high > 100.0)
    }

    @Test
    fun invalidIntervalFailsClosedInsteadOfDividingByZero() {
        val result = StockMovementAnalyzer().analyze(snapshot(now.minusSeconds(60)).copy(intervalMinutes = 0), Horizon.TEN, now)
        assertEquals(Direction.NEUTRAL_INSUFFICIENT_DATA, result.direction)
        assertTrue(result.warnings.any { it.contains("interval") })
    }

    @Test
    fun dailyProjectionUsesDailyCandlesAndFailsClosedWhenTooOld() {
        val latest = now.minusSeconds(6 * 24 * 60 * 60L)
        val daily = snapshot(latest).copy(
            intervalMinutes = 1_440,
            candles = candles(latest, includeVolume = true).mapIndexed { index, candle ->
                candle.copy(timestamp = latest.minusSeconds((29L - index) * 24 * 60 * 60))
            },
        )
        val result = StockMovementAnalyzer().analyze(daily, Horizon.FIVE_DAYS, now)
        assertEquals(Direction.NEUTRAL_INSUFFICIENT_DATA, result.direction)
        assertTrue(result.warnings.any { it.contains("stale") })
    }

    @Test
    fun freshTimestampedNewsContributesAndStaleNewsIsExcluded() {
        val source = snapshot(now.minusSeconds(60))
        val fresh = TimestampedSentiment(0.8, "Verified test source", now.minusSeconds(600), "Earnings outlook improves", scoringMethod = "Test method")
        val stale = TimestampedSentiment(-1.0, "Old test source", now.minusSeconds(3 * 24 * 60 * 60), "Old headline", scoringMethod = "Test method")
        val result = StockMovementAnalyzer().analyze(
            source.copy(news = NewsSentimentBatch("Mock provider (test only)", now, listOf(fresh, stale))),
            Horizon.TEN,
            now,
        )
        assertEquals(0.8, result.indicators?.sentimentAverage ?: 0.0, 0.0001)
        assertTrue(result.signals.any { it.name == "News sentiment" && it.contribution != null })
        assertEquals(1, result.news?.items?.size)
        assertEquals("Earnings outlook improves", result.news?.items?.single()?.headline)
    }

    @Test
    fun intradayFreshnessDoesNotRelaxOvernightOnWeekendsOrAtDstChanges() {
        val times = listOf(
            "2026-08-12T02:00:00Z", "2026-08-12T06:00:00Z", "2026-08-12T12:00:00Z",
            "2026-08-15T16:00:00Z", "2026-08-17T00:30:00Z",
            "2026-03-08T07:30:00Z", "2026-11-01T06:30:00Z",
        )
        for (text in times) {
            val at = Instant.parse(text)
            for (age in listOf(-30L, 60L, 900L, 901L, 960L, 14_400L)) {
                val source = snapshot(at.minusSeconds(age)).copy(retrievedAt = at)
                val result = StockMovementAnalyzer().analyze(source, Horizon.TEN, at)
                assertEquals("$text age seconds=$age", age < 0 || age > 900, result.recommendation == Recommendation.UNAVAILABLE)
            }
        }
    }

    @Test
    fun staleQuoteCannotBeRescuedByFreshCandlesOrRetainedOvernightPrice() {
        val at = Instant.parse("2026-08-12T06:00:00Z")
        val source = snapshot(at.minusSeconds(60))
        val result = StockMovementAnalyzer().analyze(source.copy(
            quote = source.quote!!.copy(timestamp = at.minusSeconds(3600), overnightPrice = 150.0),
        ), Horizon.TEN, at)
        assertEquals(Recommendation.UNAVAILABLE, result.recommendation)
        assertTrue(result.warnings.any { it.contains("Latest quote is stale") })
    }

    @Test
    fun gapInsideHorizonFailsClosedAndEnoughNewBarsRecoverWithoutOldIndicators() {
        val source = snapshot(now.minusSeconds(60))
        val gapped = source.candles.mapIndexed { index, candle ->
            if (index < 25) candle.copy(timestamp = candle.timestamp.minusSeconds(3600)) else candle
        }
        val blocked = StockMovementAnalyzer().analyze(source.copy(candles = gapped), Horizon.TEN, now)
        assertEquals(Recommendation.UNAVAILABLE, blocked.recommendation)
        assertTrue(blocked.warnings.any { it.contains("continuous") })
        val old = source.candles.map { it.copy(timestamp = it.timestamp.minusSeconds(7200), close = 1.0) }
        val recovered = StockMovementAnalyzer().analyze(source.copy(candles = old + source.candles), Horizon.TEN, now)
        val baseline = StockMovementAnalyzer().analyze(source, Horizon.TEN, now)
        assertEquals(baseline.indicators, recovered.indicators)
        assertEquals(baseline.projectedPriceRange, recovered.projectedPriceRange)
        assertTrue(recovered.warnings.any { it.contains("Earlier intraday bars") })
    }

    @Test
    fun volumeDoesNotCompareRegularAndAfterHoursBars() {
        val at = Instant.parse("2026-08-11T20:05:00Z")
        val source = snapshot(at.minusSeconds(60))
        val result = StockMovementAnalyzer().analyze(source, Horizon.TEN, at)
        assertEquals(null, result.indicators?.relativeVolume)
        assertTrue(result.warnings.any { it.contains("liquidity and spreads are unmeasured") })
        assertTrue(result.recommendation != Recommendation.UNAVAILABLE)
    }

    @Test
    fun overnightMidnightIsContinuousAndDailyBarsKeepTradingSessionSemantics() {
        val at = Instant.parse("2026-08-12T04:15:00Z")
        val overnight = StockMovementAnalyzer().analyze(snapshot(at.minusSeconds(60)), Horizon.TEN, at)
        assertTrue(overnight.indicators?.relativeVolume != null)
        assertEquals("Overnight", MarketHoursPolicy.timeWindow(at))
        assertEquals("Pre-market", MarketHoursPolicy.timeWindow(Instant.parse("2026-12-01T09:00:00Z")))
        val latest = now.minusSeconds(3 * 24 * 3600)
        val source = snapshot(latest)
        val daily = StockMovementAnalyzer().analyze(source.copy(
            intervalMinutes = 1440,
            candles = source.candles.mapIndexed { index, candle ->
                candle.copy(timestamp = latest.minusSeconds((29L - index) * 86400))
            },
        ), Horizon.FIVE_DAYS, now)
        assertTrue(daily.recommendation != Recommendation.UNAVAILABLE)
    }

    @Test
    fun plannedPacificScheduleHonorsEveryBoundaryAndWeeklyClosure() {
        val cases = mapOf(
            "2026-08-12T00:00:00Z" to MarketSession.MAINTENANCE_BREAK,
            "2026-08-12T00:59:59Z" to MarketSession.MAINTENANCE_BREAK,
            "2026-08-12T01:00:00Z" to MarketSession.OVERNIGHT,
            "2026-08-12T07:59:59Z" to MarketSession.OVERNIGHT,
            "2026-08-12T08:00:00Z" to MarketSession.PRE_MARKET,
            "2026-08-12T13:29:59Z" to MarketSession.PRE_MARKET,
            "2026-08-12T13:30:00Z" to MarketSession.REGULAR,
            "2026-08-12T19:59:59Z" to MarketSession.REGULAR,
            "2026-08-12T20:00:00Z" to MarketSession.AFTER_HOURS,
            "2026-08-12T23:59:59Z" to MarketSession.AFTER_HOURS,
            "2026-08-15T00:00:00Z" to MarketSession.CLOSED,
            "2026-08-17T00:59:59Z" to MarketSession.CLOSED,
            "2026-08-17T01:00:00Z" to MarketSession.OVERNIGHT,
            "2026-12-02T01:00:00Z" to MarketSession.MAINTENANCE_BREAK,
            "2026-12-02T02:00:00Z" to MarketSession.OVERNIGHT,
        )
        cases.forEach { (text, expected) ->
            assertEquals(text, expected, MarketHoursPolicy.sessionAt(Instant.parse(text)))
        }
    }

    private fun snapshot(latest: Instant): MarketSnapshot {
        val candles = candles(latest, includeVolume = true)
        return MarketSnapshot("MSFT", "Mock provider (test only)", now, 1, Quote("MSFT", candles.last().close, latest, "Mock provider (test only)"), candles)
    }

    private fun candles(latest: Instant, includeVolume: Boolean): List<Candle> =
        (0 until 30).map { index ->
            val close = 100.0 + index
            Candle(latest.minusSeconds((29L - index) * 60), close - 0.2, close + 0.4, close - 0.4, close, if (includeVolume) 1_000L + index * 20 else null)
        }
}