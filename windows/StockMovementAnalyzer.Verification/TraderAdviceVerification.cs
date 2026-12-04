using StockMovementAnalyzer.Windows;
using System.Net;
using System.Net.Http;
using System.Text.Json;

internal static class TraderAdviceVerification
{
    public static void Run(string root)
    {
        var now = DateTimeOffset.UtcNow;
        AnalysisResult Result(bool daily)
        {
            var candles = Enumerable.Range(0, 30).Select(index => new Candle(
                now.AddMinutes((index - 30) * (daily ? 1440 : 1)), 100 + index, 101 + index, 99 + index, 100 + index, 1000)).ToList();
            return new StockAnalyzerEngine().Analyze(new MarketSnapshot("TEST", "Isolated fixture", now, daily ? 1440 : 1,
                new Quote("TEST", 129, now.AddMinutes(-1), "Isolated fixture"), candles), daily ? HorizonDefinition.All[7] : HorizonDefinition.All[0], now);
        }
        var intraday = Result(false);
        var daily = Result(true);
        var day = TraderAdvicePolicy.Evaluate(intraday, TraderProfile.DayTrader, now);
        var longTerm = TraderAdvicePolicy.Evaluate(daily, TraderProfile.LongTerm, now);
        var retirement = TraderAdvicePolicy.Evaluate(daily, TraderProfile.NearRetirement, now);
        Require(day.ModelReviewAllowed && day.Summary.Contains("avoid chasing"), "Day traders must receive intraday setup guidance.");
        Require(longTerm.ModelReviewAllowed && longTerm.Summary.Contains("durability") && longTerm.Details.Contains("not a multi-year valuation"),
            "Long-term advice must distinguish a daily technical trend from multi-year valuation.");
        Require(retirement.ModelReviewAllowed && retirement.Summary == "Capital-preservation review" && retirement.Details.Contains("Principal is not guaranteed"),
            "Retirement guidance must not imply capital safety.");
        Require(TraderAdvicePolicy.Evaluate(daily with { Direction = Direction.Down }, TraderProfile.NearRetirement, now).Summary ==
                "Drawdown warning: review capital risk", "Negative daily trends must surface drawdown risk.");
        foreach (var profile in Enum.GetValues<TraderProfile>())
        {
            var mismatch = TraderAdvicePolicy.Evaluate(profile == TraderProfile.DayTrader ? daily : intraday, profile, now);
            Require(!mismatch.ModelReviewAllowed && mismatch.Summary.StartsWith("Choose a "), "Profile/timeframe mismatches must gate local reviews.");
        }
        foreach (var source in new AnalysisResult?[]
        {
            null, intraday with { Recommendation = Recommendation.Unavailable },
            intraday with { LastDataTimestamp = now.AddSeconds(-901) },
            intraday with { Quote = intraday.Quote! with { Timestamp = now.AddSeconds(-901) } },
            intraday with { Quote = intraday.Quote! with { Timestamp = now.AddSeconds(1) } },
            intraday with { Quote = intraday.Quote! with { Provider = "Other" } },
        })
            Require(!TraderAdvicePolicy.Evaluate(source, TraderProfile.DayTrader, now).ModelReviewAllowed,
                "Unavailable, stale, future or wrong-provider evidence must not produce supported profile advice.");
        var thin = TraderAdvicePolicy.Evaluate(intraday with { Indicators = intraday.Indicators! with { RelativeVolume = 0.4 } }, TraderProfile.DayTrader, now);
        Require(thin.Summary == "Thin-volume setup: wait for confirmation", "Low volume must produce an execution caution rather than a stronger entry signal.");
        var store = new AppStore(Path.Combine(root, "profile-settings.json"));
        var settings = store.Load();
        Require(settings.TraderProfile == TraderProfile.DayTrader, "Legacy settings must default to the intraday-compatible day-trader profile.");
        foreach (var profile in Enum.GetValues<TraderProfile>())
        {
            store.Save(settings with { TraderProfile = profile });
            Require(store.Load().TraderProfile == profile, "Every trader profile must survive a settings reload.");
        }
        var row = new StockRow("TEST", null, null);
        row.ApplyTechnical(intraday);
        var review = new ModelReview("HOLD", 120, 135, "Isolated fixture.") { Guidance = "Review the selected profile's technical context and risk." };
        row.ApplyModel(review, "isolated-fixture");
        Require(row.ModelDetails.Contains("Day trader") && row.ModelDetails.Contains(review.Guidance), "Expanded model details must identify their profile and display generated guidance.");
        var technical = row.Technical;
        var changed = new HashSet<string?>();
        row.PropertyChanged += (_, args) => changed.Add(args.PropertyName);
        row.SetTraderProfile(TraderProfile.NearRetirement);
        Require(row.AdviceSummary.StartsWith("Choose a ") && row.ModelDetails.Contains("Trader type changed"),
            "Changing profile must recalculate advice and clear the previous local-model review.");
        Require(row.Technical == technical && !changed.Overlaps(
                [nameof(StockRow.Price), nameof(StockRow.Technical), nameof(StockRow.PriceFlashBrush), nameof(StockRow.RefreshChange)]),
            "Changing profile must not reapply prices, technical results, or price-flash baselines.");
        var pending = row.ModelDetails;
        row.ApplyModel(review, "outdated-profile-fixture");
        Require(row.ModelDetails == pending, "A delayed old-profile model result must not replace the new profile's state.");
        row.ApplyTechnical(daily);
        Require(row.AdviceSummary == retirement.Summary, "Rows must show the selected profile's daily guidance.");
        row.ApplyModel(review with { TraderProfile = TraderProfile.NearRetirement }, "isolated-fixture");
        Require(row.ModelDetails.Contains("Near-retirement investor"), "Matching reviews must be displayed for the new profile.");
        row.ApplyDataError("Isolated unavailable fixture.");
        Require(row.AdviceSummary == "Wait for validated evidence", "Data failures must clear supported profile advice.");
        VerifyModelProfiles(intraday, daily, now).GetAwaiter().GetResult();
    }

    private static async Task VerifyModelProfiles(AnalysisResult intraday, AnalysisResult daily, DateTimeOffset now)
    {
        using var handler = new ProfileModelHandler();
        using var http = new HttpClient(handler);
        var client = new OllamaClient(http, () => now);
        foreach (var profile in Enum.GetValues<TraderProfile>())
        {
            var result = profile == TraderProfile.DayTrader ? intraday : daily;
            var review = await client.ReviewAsync("http://127.0.0.1:11434", "isolated-fixture", result, CancellationToken.None, profile);
            var prompt = handler.Prompts[^1];
            Require(review.TraderProfile == profile && prompt.Contains(TraderAdvicePolicy.Label(profile)) &&
                    prompt.Contains(TraderAdvicePolicy.Focus(profile)) && prompt.Contains("Do not prescribe portfolio allocations") &&
                    prompt.Contains("does not change baseline signals"),
                "Every profile must reach the prompt with its focus and safeguards, and stamp the returned review.");
        }
        var count = handler.Prompts.Count;
        foreach (var profile in Enum.GetValues<TraderProfile>())
        {
            var rejected = false;
            try
            {
                await client.ReviewAsync("http://127.0.0.1:11434", "isolated-fixture",
                    profile == TraderProfile.DayTrader ? daily : intraday, CancellationToken.None, profile);
            }
            catch (InvalidOperationException error) when (error.Message.StartsWith("Choose a ")) { rejected = true; }
            Require(rejected && handler.Prompts.Count == count, "Mismatched horizons must be rejected before making a model request.");
        }
        foreach (var invalid in new[] { "", new string('x', 1201) })
        {
            handler.Guidance = invalid;
            var rejected = false;
            try { await client.ReviewAsync("http://127.0.0.1:11434", "isolated-fixture", intraday, CancellationToken.None); }
            catch (InvalidOperationException error) when (error.Message.Contains("profile guidance")) { rejected = true; }
            Require(rejected, "Missing or oversized model guidance must fail explicitly, not masquerade as a successful review.");
        }
        handler.Guidance = "Day trader: historical scenario only; revalidate with fresh prices.";
        var historicalClient = new OllamaClient(http, () => now.AddDays(1));
        var historical = await historicalClient.ReviewAsync("http://127.0.0.1:11434", "isolated-fixture",
            intraday with { HistoricalAsOf = now }, CancellationToken.None);
        Require(historical.Guidance == handler.Guidance && handler.Prompts[^1].Contains("HISTORICAL as of") &&
                handler.Prompts[^1].Contains("not current targets"),
            "Historical model guidance must explicitly distinguish saved-price scenarios from live advice.");
    }

    private sealed class ProfileModelHandler : HttpMessageHandler
    {
        public List<string> Prompts { get; } = [];
        public string Guidance { get; set; } = "Review the selected profile's technical context, confirmation and risk.";
        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            using var document = JsonDocument.Parse(await request.Content!.ReadAsStringAsync(cancellationToken));
            Prompts.Add(document.RootElement.GetProperty("prompt").GetString()!);
            return new(HttpStatusCode.OK)
            {
                Content = new StringContent(JsonSerializer.Serialize(new
                {
                    response = JsonSerializer.Serialize(new { recommendation = "HOLD", low = 120, high = 135, rationale = "Isolated fixture.", guidance = Guidance })
                }))
            };
        }
    }

    private static void Require(bool condition, string message) { if (!condition) throw new InvalidOperationException(message); }
}
