package com.wolffentp.stockanalyzer.domain

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TraderAdviceTest {
    private val now = Instant.parse("2026-12-04T18:00:00Z")

    @Test
    fun profilesProduceDistinctEvidenceBasedGuidance() {
        val day = TraderAdvicePolicy.evaluate(result(false), TraderProfile.DAY_TRADER, now)
        val longTerm = TraderAdvicePolicy.evaluate(result(true), TraderProfile.LONG_TERM, now)
        val retirement = TraderAdvicePolicy.evaluate(result(true), TraderProfile.NEAR_RETIREMENT, now)
        assertTrue(day.modelReviewAllowed && day.summary.contains("avoid chasing"))
        assertTrue(longTerm.modelReviewAllowed && longTerm.summary.contains("durability"))
        assertTrue(longTerm.details.contains("not a multi-year valuation"))
        assertTrue(retirement.modelReviewAllowed && retirement.summary == "Capital-preservation review")
        assertTrue(retirement.details.contains("Principal is not guaranteed"))
        val falling = TraderAdvicePolicy.evaluate(result(true).copy(direction = Direction.DOWN), TraderProfile.NEAR_RETIREMENT, now)
        assertEquals("Drawdown warning: review capital risk", falling.summary)
    }

    @Test
    fun mismatchedTimeframesWithholdProfileSetupsAndModelReviews() {
        for (profile in TraderProfile.entries) {
            val advice = TraderAdvicePolicy.evaluate(result(!profile.requiresDaily), profile, now)
            assertFalse(advice.modelReviewAllowed)
            assertTrue(advice.summary.startsWith("Choose a "))
            assertTrue(advice.details.contains("Baseline analysis remains visible"))
        }
    }

    @Test
    fun unavailableStaleFutureAndWrongProviderEvidenceNeverBecomesAdvice() {
        val source = result(false)
        val invalid = listOf(
            null, source.copy(recommendation = Recommendation.UNAVAILABLE),
            source.copy(lastDataTimestamp = now.minusSeconds(901)),
            source.copy(quote = source.quote!!.copy(timestamp = now.minusSeconds(901))),
            source.copy(quote = source.quote.copy(timestamp = now.plusSeconds(1))),
            source.copy(quote = source.quote.copy(provider = "Other")),
        )
        invalid.forEach { assertFalse(TraderAdvicePolicy.evaluate(it, TraderProfile.DAY_TRADER, now).modelReviewAllowed) }
    }

    @Test
    fun thinVolumeAndMissingVolumeAreExplicitWithoutInventingLiquidity() {
        val source = result(false)
        val thin = TraderAdvicePolicy.evaluate(source.copy(indicators = source.indicators!!.copy(relativeVolume = 0.4)), TraderProfile.DAY_TRADER, now)
        assertEquals("Thin-volume setup: wait for confirmation", thin.summary)
        val missing = TraderAdvicePolicy.evaluate(source.copy(indicators = source.indicators.copy(relativeVolume = null)), TraderProfile.DAY_TRADER, now)
        assertTrue(missing.details.contains("Volume confirmation is unavailable"))
        assertTrue(missing.details.contains("order-book depth are unmeasured"))
    }

    private fun result(daily: Boolean): AnalysisResult {
        val candles = (0 until 30).map { index ->
            val close = 100.0 + index
            Candle(now.minusSeconds((30L - index) * if (daily) 86400 else 60), close, close + 1, close - 1, close, 1000)
        }
        return StockMovementAnalyzer().analyze(
            MarketSnapshot("TEST", "Isolated fixture", now, if (daily) 1440 else 1,
                Quote("TEST", 129.0, now.minusSeconds(60), "Isolated fixture"), candles),
            if (daily) Horizon.FIVE_DAYS else Horizon.TEN, now,
        )
    }
}
