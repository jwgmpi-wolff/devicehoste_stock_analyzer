package com.wolffentp.stockanalyzer.domain

import java.time.Duration
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId

object MarketHoursPolicy {
    private val easternTime = ZoneId.of("America/New_York")
    const val SCHEDULE = "Planned 23/5 U.S. equities schedule (Pacific, America/Los_Angeles, DST-aware): Overnight 6 PM-1 AM; pre-market 1-6:30 AM; regular 6:30 AM-1 PM; after-hours 1-5 PM; maintenance break 5-6 PM. Weekly window assumed Sunday 6 PM-Friday 5 PM. Holidays, early closes, venue rollout, and symbol eligibility require provider/venue confirmation; this schedule is not proof of live coverage. Crypto may trade outside this equities schedule."
    const val BEHAVIORAL_CONTEXT = """Extended-hours scenarios, not guaranteed outcomes:
1. Overnight price discovery: earnings, geopolitical events, and economic news may move prices before the regular open.
2. Opening volatility: overnight adjustments may reduce opening gaps, but opening volatility can remain high.
3. Algorithmic trading: longer operating hours may increase competition and short-term price movements.
4. International participation: Asian and European investors may trade during their local business hours.
5. Liquidity: thin overnight volume may mean wider bid-ask spreads and sharper swings.
6. Retail behavior: more frequent monitoring may encourage impulsive reactions; alerts are not trade instructions.
7. Institutional execution: institutions may distribute trades across more hours.
These possibilities do not change directional weights or establish causation. Spreads, order books, investor flows, and venue calendars are not supplied by this analysis."""

    @Suppress("UNUSED_PARAMETER")
    fun effectiveFreshnessMinutes(horizon: Horizon, now: Instant): Long {
        return horizon.freshnessMinutes
    }

    fun sessionAt(timestamp: Instant): MarketSession {
        val local = timestamp.atZone(easternTime)
        val minute = local.hour * 60 + local.minute
        if (local.dayOfWeek == DayOfWeek.SATURDAY ||
            local.dayOfWeek == DayOfWeek.SUNDAY && minute < 21 * 60 ||
            local.dayOfWeek == DayOfWeek.FRIDAY && minute >= 20 * 60
        ) return MarketSession.CLOSED
        return when {
            minute >= 20 * 60 && minute < 21 * 60 -> MarketSession.MAINTENANCE_BREAK
            minute < 4 * 60 || minute >= 21 * 60 -> MarketSession.OVERNIGHT
            minute < 9 * 60 + 30 -> MarketSession.PRE_MARKET
            minute < 16 * 60 -> MarketSession.REGULAR
            else -> MarketSession.AFTER_HOURS
        }
    }

    fun timeWindow(timestamp: Instant): String = when (sessionAt(timestamp)) {
        MarketSession.OVERNIGHT -> "Overnight"
        MarketSession.PRE_MARKET -> "Pre-market"
        MarketSession.REGULAR -> "Regular"
        MarketSession.AFTER_HOURS -> "After-hours"
        MarketSession.MAINTENANCE_BREAK -> "Maintenance break"
        MarketSession.CLOSED -> "Closed"
    }

    fun analysisCandles(candles: List<Candle>, horizon: Horizon): List<Candle> {
        val ordered = candles.sortedBy { it.timestamp }
        if (horizon.isDaily) return ordered
        val lastGap = ordered.zipWithNext().indexOfLast { (first, second) ->
            Duration.between(first.timestamp, second.timestamp) != Duration.ofMinutes(horizon.candleIntervalMinutes.toLong())
        }
        return ordered.drop(lastGap + 1)
    }

    fun volumeCandles(candles: List<Candle>, horizon: Horizon): List<Candle> {
        if (horizon.isDaily || candles.isEmpty()) return candles
        val window = timeWindow(candles.last().timestamp)
        return candles.takeLastWhile { timeWindow(it.timestamp) == window }
    }

    fun context(horizon: Horizon, timestamp: Instant?): List<String> = buildList {
        if (horizon.isDaily) return@buildList
        add(SCHEDULE)
        add("24-hour analysis requires fresh provider evidence even during scheduled sessions. Closures, holidays, daily breaks, and missing overnight coverage are not filled. Retained session prices are historical context only.")
        if (timestamp != null) {
            val window = timeWindow(timestamp)
            add("Latest candle scheduled time window: $window (America/New_York, DST-aware); this is not confirmation that a venue is open.")
            if (window != "Regular") add("Extended-hours liquidity and spreads are unmeasured. Thin trading may amplify swings; a projected range is not an execution-price guarantee.")
        }
        add("Volume compares only the current ET time window, not a time-of-day historical baseline. Confidence is signal strength, not a calibrated probability. Behavioral scenarios are not directional evidence.")
    }
}
