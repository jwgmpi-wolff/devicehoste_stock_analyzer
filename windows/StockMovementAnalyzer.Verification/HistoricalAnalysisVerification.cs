using StockMovementAnalyzer.Windows;

internal static class HistoricalAnalysisVerification
{
    public static void Run(string root)
    {
        var now = DateTimeOffset.UtcNow;
        var old = now.AddDays(-2);
        var history = new MarketHistoryStore(Path.Combine(root, "historical-analysis.jsonl"));
        var horizon = HorizonDefinition.All[0];
        Require(history.AnalyzeSaved("TEST", "Isolated fixture", horizon, now, "Unavailable") is null,
            "No history must not produce invented analysis.");
        var candles = Enumerable.Range(0, 30).Select(index =>
            new Candle(old.AddMinutes(index - 30), 100 + index, 101 + index, 99 + index, 100 + index, 1000)).ToList();
        history.Save(new("TEST", "Isolated fixture", old, 1, null, candles));
        history.Save(new("TEST", "Isolated fixture", now, 1, null,
            candles.TakeLast(3).Select((candle, index) => candle with { Timestamp = now.AddMinutes(index - 3) }).ToList()));
        history.Save(new("TEST", "Other fixture", now, 1, null,
            candles.Select(candle => candle with { Open = 999, High = 1000, Low = 998, Close = 999 }).ToList()));
        var result = history.AnalyzeSaved("TEST", "Isolated fixture", horizon, now, "Live quote stale")
            ?? throw new InvalidOperationException("Saved continuous history must support technical analysis.");
        Require(result.HistoricalAsOf == old && result.Quote?.Price == 129 && result.ProjectedPriceRange is not null &&
                result.SourceAgeMinutes > 2880 && result.HistorySummary.Contains("33 one-minute bars"),
            "Use the latest supported continuous block, preserve actual age, and report training-history coverage.");
        Require(result.Warnings.Any(warning => warning.Contains("Live quote stale")) &&
                TraderAdvicePolicy.Evaluate(result, TraderProfile.DayTrader, now).Summary.StartsWith("Historical:"),
            "Historical advice must disclose the original live limitation and never appear as live evidence.");
        Require(!history.Context("TEST", 1, now, "Isolated fixture").Contains("999") &&
                history.AnalyzeSaved("TEST", "Missing provider", horizon, now, "Unavailable") is null &&
                history.AnalyzeSaved("TEST", "Isolated fixture", HorizonDefinition.All[6], now, "Unavailable") is null,
            "History must not mix providers or substitute daily/minute horizons.");
        var row = new StockRow("TEST", 2, 100);
        row.ApplyTechnical(result);
        Require(row.Technical.StartsWith("HISTORICAL ") && row.Price.EndsWith("(saved)") &&
                row.SourceDetails.Contains(old.ToString("O")) && row.HoldingValue == "Unavailable" &&
                row.RefreshChange == "Unavailable" && row.HistoryDetails.Contains("33 one-minute bars"),
            "Table/details must show historical projections and provenance without pretending saved prices are live holding values.");
        var export = Path.Combine(root, "historical-training-export.jsonl");
        history.Export(export);
        var lines = File.ReadAllLines(export);
        Require(lines.Length == 63 && !File.ReadAllText(export).Contains("HistoricalAsOf"),
            "Historical analysis must not contaminate raw completed-price training exports with model predictions.");
        var invalid = result with { HistoricalAsOf = now.AddMinutes(1) };
        Require(!TraderAdvicePolicy.Evaluate(invalid, TraderProfile.DayTrader, now).ModelReviewAllowed,
            "A future-dated historical cutoff must never bypass evidence validation.");
    }

    private static void Require(bool condition, string message) { if (!condition) throw new InvalidOperationException(message); }
}
