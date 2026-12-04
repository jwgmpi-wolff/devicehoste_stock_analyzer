namespace StockMovementAnalyzer.Windows;

public static class MarketHoursPolicy
{
    private static readonly TimeZoneInfo EasternTime = TimeZoneInfo.FindSystemTimeZoneById("Eastern Standard Time");
    public const string Schedule = "Planned 23/5 U.S. equities schedule (Pacific, America/Los_Angeles, DST-aware): Overnight 6 PM-1 AM; pre-market 1-6:30 AM; regular 6:30 AM-1 PM; after-hours 1-5 PM; maintenance break 5-6 PM. Weekly window assumed Sunday 6 PM-Friday 5 PM. Holidays, early closes, venue rollout, and symbol eligibility require provider/venue confirmation; this schedule is not proof of live coverage. Crypto may trade outside this equities schedule.";

    public const string BehavioralContext = """
        Extended-hours scenarios, not guaranteed outcomes:
        1. Overnight price discovery: earnings, geopolitical events, and economic news may move prices before the regular open.
        2. Opening volatility: overnight adjustments may reduce opening gaps, but opening volatility can remain high.
        3. Algorithmic trading: longer operating hours may increase competition and short-term price movements.
        4. International participation: Asian and European investors may trade during their local business hours.
        5. Liquidity: thin overnight volume may mean wider bid-ask spreads and sharper swings.
        6. Retail behavior: more frequent monitoring may encourage impulsive reactions; alerts are not trade instructions.
        7. Institutional execution: institutions may distribute trades across more hours.
        These possibilities do not change directional weights or establish causation. Spreads, order books, investor flows, and venue calendars are not supplied by this analysis.
        """;

    public static string TimeWindow(DateTimeOffset timestamp)
    {
        var local = TimeZoneInfo.ConvertTime(timestamp, EasternTime);
        var minute = local.Hour * 60 + local.Minute;
        if (local.DayOfWeek == DayOfWeek.Saturday ||
            local.DayOfWeek == DayOfWeek.Sunday && minute < 21 * 60 ||
            local.DayOfWeek == DayOfWeek.Friday && minute >= 20 * 60) return "Closed";
        return minute switch
        {
            >= 20 * 60 and < 21 * 60 => "Maintenance break",
            < 4 * 60 or >= 21 * 60 => "Overnight",
            < 9 * 60 + 30 => "Pre-market",
            < 16 * 60 => "Regular",
            _ => "After-hours",
        };
    }

    public static IReadOnlyList<Candle> AnalysisCandles(IReadOnlyList<Candle> candles, HorizonDefinition horizon)
    {
        var ordered = candles.OrderBy(candle => candle.Timestamp).ToList();
        if (horizon.IsDaily) return ordered;
        var start = 0;
        for (var index = 1; index < ordered.Count; index++)
            if (ordered[index].Timestamp - ordered[index - 1].Timestamp != TimeSpan.FromMinutes(horizon.CandleIntervalMinutes))
                start = index;
        return ordered.Skip(start).ToList();
    }

    public static IReadOnlyList<Candle> VolumeCandles(IReadOnlyList<Candle> candles, HorizonDefinition horizon)
    {
        if (horizon.IsDaily || candles.Count == 0) return candles;
        var window = TimeWindow(candles[^1].Timestamp);
        return candles.Reverse().TakeWhile(candle => TimeWindow(candle.Timestamp) == window).Reverse().ToList();
    }

    public static IReadOnlyList<string> Context(HorizonDefinition horizon, DateTimeOffset? timestamp)
    {
        if (horizon.IsDaily) return [];
        var context = new List<string>
        {
            Schedule,
            "24-hour analysis requires fresh provider evidence even during scheduled sessions. Closures, holidays, daily breaks, and missing overnight coverage are not filled. Retained session prices are historical context only.",
        };
        if (timestamp is DateTimeOffset latest)
        {
            var window = TimeWindow(latest);
            context.Add($"Latest candle scheduled time window: {window} (America/New_York, DST-aware); this is not confirmation that a venue is open.");
            if (window != "Regular") context.Add("Extended-hours liquidity and spreads are unmeasured. Thin trading may amplify swings; a projected range is not an execution-price guarantee.");
        }
        context.Add("Volume compares only the current ET time window, not a time-of-day historical baseline. Confidence is signal strength, not a calibrated probability. Behavioral scenarios are not directional evidence.");
        return context;
    }
}
