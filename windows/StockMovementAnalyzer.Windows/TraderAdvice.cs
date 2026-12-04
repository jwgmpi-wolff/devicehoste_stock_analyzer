using System.Text.Json.Serialization;

namespace StockMovementAnalyzer.Windows;

[JsonConverter(typeof(JsonStringEnumConverter<TraderProfile>))]
public enum TraderProfile { DayTrader, LongTerm, NearRetirement }
public sealed record TraderProfileOption(TraderProfile Value, string Label);
public sealed record TraderAdvice(string Summary, string Details, bool ModelReviewAllowed);

public static class TraderAdvicePolicy
{
    public const string Disclaimer = "Educational technical guidance only, not personalized investment advice or a trade instruction. Profile selection does not change baseline signals, weights, price ranges, or confidence. Confidence is not a calibrated probability.";
    public static IReadOnlyList<TraderProfileOption> Profiles { get; } =
    [
        new(TraderProfile.DayTrader, "Day trader"),
        new(TraderProfile.LongTerm, "Long-term investor"),
        new(TraderProfile.NearRetirement, "Near-retirement investor"),
    ];
    public static string Label(TraderProfile profile) => profile switch
    {
        TraderProfile.DayTrader => "Day trader",
        TraderProfile.LongTerm => "Long-term investor",
        TraderProfile.NearRetirement => "Near-retirement investor",
        _ => throw new ArgumentOutOfRangeException(nameof(profile)),
    };
    public static string Focus(TraderProfile profile) => profile switch
    {
        TraderProfile.DayTrader => "Focus on intraday setup confirmation and execution uncertainty. Extended-hours liquidity, spreads, and fills are not guaranteed.",
        TraderProfile.LongTerm => "Focus on daily trend persistence. A 1/5/10-day technical window is not a multi-year valuation or investment thesis; do not chase intraday noise.",
        TraderProfile.NearRetirement => "Focus on capital preservation and drawdown awareness. Retirement readiness, income needs, withdrawals, diversification, and suitability cannot be inferred from a stock chart. Principal is not guaranteed.",
        _ => throw new ArgumentOutOfRangeException(nameof(profile)),
    };

    public static TraderAdvice Evaluate(AnalysisResult? result, TraderProfile profile, DateTimeOffset? currentTime = null)
    {
        var now = currentTime ?? DateTimeOffset.UtcNow;
        TraderAdvice Advice(string summary, string detail, bool allowed = false) =>
            new(summary, $"Trader type: {Label(profile)}\n{Focus(profile)}\n{detail}\n{Disclaimer}", allowed);
        if (result is null || result.Recommendation == Recommendation.Unavailable)
            return Advice("Wait for validated evidence", "Current validated price analysis is unavailable. No profile-specific setup or local-model review is supported.");
        var evidenceTime = result.HistoricalAsOf ?? now;
        var freshness = TimeSpan.FromMinutes(StockAnalyzerEngine.EffectiveFreshnessMinutes(result.Horizon, evidenceTime));
        if (result.LastDataTimestamp is not DateTimeOffset timestamp || result.Quote is not Quote quote ||
            !double.IsFinite(quote.Price) || quote.Price <= 0 || quote.Provider != result.Provider ||
            evidenceTime > now || timestamp > evidenceTime || quote.Timestamp > evidenceTime ||
            evidenceTime - timestamp > freshness || evidenceTime - quote.Timestamp > freshness)
            return Advice("Wait for fresh evidence", "The saved analysis or quote is stale, invalid, or future-dated. Refresh before evaluating this profile.");
        if ((profile != TraderProfile.DayTrader) != result.Horizon.IsDaily)
        {
            var required = profile == TraderProfile.DayTrader ? "a 10-60 minute horizon" : "a 1/5/10-day horizon";
            return Advice($"Choose {required}", $"The selected {result.Horizon.Label} horizon does not match this profile. Baseline analysis remains visible, but profile-specific setup guidance and local-model review are withheld.");
        }
        var thinVolume = result.Indicators?.RelativeVolume is < 0.5;
        var extendedMomentum = result.Indicators?.Rsi is >= 70;
        var summary = profile switch
        {
            TraderProfile.DayTrader when thinVolume => "Thin-volume setup: wait for confirmation",
            TraderProfile.DayTrader when extendedMomentum => "Extended momentum: avoid chasing",
            TraderProfile.DayTrader when result.Direction == Direction.Up => "Upward setup: seek confirmation",
            TraderProfile.DayTrader when result.Direction == Direction.Down => "Downward setup: review downside",
            TraderProfile.DayTrader => "No clear setup: monitor",
            TraderProfile.LongTerm when result.Direction == Direction.Up => "Daily uptrend: review durability",
            TraderProfile.LongTerm when result.Direction == Direction.Down => "Daily downtrend: review thesis",
            TraderProfile.LongTerm => "Mixed daily trend: monitor",
            TraderProfile.NearRetirement when result.Direction == Direction.Down => "Drawdown warning: review capital risk",
            TraderProfile.NearRetirement => "Capital-preservation review",
            _ => throw new ArgumentOutOfRangeException(nameof(profile)),
        };
        var direction = result.Direction switch { Direction.Up => "UP", Direction.Down => "DOWN", _ => "NEUTRAL" };
        var detail = new List<string> { $"Observed technical direction: {direction} on {result.Horizon.Label}; source {timestamp:O} ({result.Provider})." };
        if (result.HistoricalAsOf is { } asOf)
            detail.Add($"HISTORICAL context as of {asOf:O}. This is a saved-price scenario, not a live setup. Revalidate against fresh prices before considering action.");
        if (extendedMomentum) detail.Add("RSI is at or above 70; extended momentum does not prove a reversal.");
        if (thinVolume) detail.Add("Latest volume is below half the recent baseline; thin-volume moves need caution.");
        if (profile == TraderProfile.DayTrader) detail.Add("Bid-ask spreads and order-book depth are unmeasured. Use setup confirmation rather than assuming an executable price or a guaranteed opening gap.");
        if (result.Indicators?.RelativeVolume is null) detail.Add("Volume confirmation is unavailable; no volume or liquidity assumption was substituted.");
        if (profile == TraderProfile.NearRetirement) detail.Add("Review concentration and liquidity needs with a qualified adviser; no asset allocation, withdrawal rate, retirement-income projection, or safety guarantee is calculated.");
        return Advice(result.HistoricalAsOf is null ? summary : $"Historical: {summary}", string.Join("\n", detail), true);
    }
}
