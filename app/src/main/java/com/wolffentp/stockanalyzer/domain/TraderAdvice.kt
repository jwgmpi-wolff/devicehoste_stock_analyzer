package com.wolffentp.stockanalyzer.domain

import java.time.Duration
import java.time.Instant
import kotlinx.serialization.Serializable

@Serializable
enum class TraderProfile(val label: String, val requiresDaily: Boolean, val focus: String) {
    DAY_TRADER("Day trader", false, "Focus on intraday setup confirmation and execution uncertainty. Extended-hours liquidity, spreads, and fills are not guaranteed."),
    LONG_TERM("Long-term investor", true, "Focus on daily trend persistence. A 1/5/10-day technical window is not a multi-year valuation or investment thesis; do not chase intraday noise."),
    NEAR_RETIREMENT("Near-retirement investor", true, "Focus on capital preservation and drawdown awareness. Retirement readiness, income needs, withdrawals, diversification, and suitability cannot be inferred from a stock chart. Principal is not guaranteed."),
}

data class TraderAdvice(val summary: String, val details: String, val modelReviewAllowed: Boolean)

object TraderAdvicePolicy {
    const val DISCLAIMER = "Educational technical guidance only, not personalized investment advice or a trade instruction. Profile selection does not change baseline signals, weights, price ranges, or confidence. Confidence is not a calibrated probability."

    fun evaluate(result: AnalysisResult?, profile: TraderProfile, now: Instant = Instant.now()): TraderAdvice {
        fun advice(summary: String, detail: String, allowed: Boolean = false) =
            TraderAdvice(summary, "Trader type: ${profile.label}\n${profile.focus}\n$detail\n$DISCLAIMER", allowed)
        if (result == null || result.recommendation == Recommendation.UNAVAILABLE) {
            return advice("Wait for validated evidence", "Current validated price analysis is unavailable. No profile-specific setup or local-model review is supported.")
        }
        val evidenceTime = result.historicalAsOf ?: now
        val freshness = Duration.ofMinutes(MarketHoursPolicy.effectiveFreshnessMinutes(result.horizon, evidenceTime))
        val timestamp = result.lastDataTimestamp
        val quote = result.quote
        if (timestamp == null || quote == null || !quote.price.isFinite() || quote.price <= 0 ||
            quote.provider != result.provider || evidenceTime.isAfter(now) || timestamp.isAfter(evidenceTime) || quote.timestamp.isAfter(evidenceTime) ||
            Duration.between(timestamp, evidenceTime) > freshness || Duration.between(quote.timestamp, evidenceTime) > freshness
        ) return advice("Wait for fresh evidence", "The saved analysis or quote is stale, invalid, or future-dated. Refresh before evaluating this profile.")
        if (profile.requiresDaily != result.horizon.isDaily) {
            val required = if (profile.requiresDaily) "a 1/5/10-day horizon" else "a 10-60 minute horizon"
            return advice("Choose $required", "The selected ${result.horizon.label} horizon does not match this profile. Baseline analysis remains visible, but profile-specific setup guidance and local-model review are withheld.")
        }
        val thinVolume = result.indicators?.relativeVolume?.let { it < 0.5 } == true
        val extendedMomentum = result.indicators?.rsi?.let { it >= 70 } == true
        val summary = when (profile) {
            TraderProfile.DAY_TRADER -> when {
                thinVolume -> "Thin-volume setup: wait for confirmation"
                extendedMomentum -> "Extended momentum: avoid chasing"
                result.direction == Direction.UP -> "Upward setup: seek confirmation"
                result.direction == Direction.DOWN -> "Downward setup: review downside"
                else -> "No clear setup: monitor"
            }
            TraderProfile.LONG_TERM -> when (result.direction) {
                Direction.UP -> "Daily uptrend: review durability"
                Direction.DOWN -> "Daily downtrend: review thesis"
                else -> "Mixed daily trend: monitor"
            }
            TraderProfile.NEAR_RETIREMENT -> if (result.direction == Direction.DOWN) "Drawdown warning: review capital risk" else "Capital-preservation review"
        }
        val detail = buildList {
            result.historicalAsOf?.let { add("HISTORICAL context as of $it. This is a saved-price scenario, not a live setup. Revalidate against fresh prices before considering action.") }
            add("Observed technical direction: ${result.direction.name} on ${result.horizon.label}; source $timestamp (${result.provider}).")
            if (extendedMomentum) add("RSI is at or above 70; extended momentum does not prove a reversal.")
            if (thinVolume) add("Latest volume is below half the recent baseline; thin-volume moves need caution.")
            if (profile == TraderProfile.DAY_TRADER) add("Bid-ask spreads and order-book depth are unmeasured. Use setup confirmation rather than assuming an executable price or a guaranteed opening gap.")
            if (result.indicators?.relativeVolume == null) add("Volume confirmation is unavailable; no volume or liquidity assumption was substituted.")
            if (profile == TraderProfile.NEAR_RETIREMENT) add("Review concentration and liquidity needs with a qualified adviser; no asset allocation, withdrawal rate, retirement-income projection, or safety guarantee is calculated.")
        }.joinToString("\n")
        return advice(if (result.historicalAsOf != null) "Historical: $summary" else summary, detail, true)
    }
}
