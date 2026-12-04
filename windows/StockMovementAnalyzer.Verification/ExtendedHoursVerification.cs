using System.Net;
using System.Net.Http;
using System.Text.Json;
using StockMovementAnalyzer.Windows;

internal static class ExtendedHoursVerification
{
    public static async Task RunAsync()
    {
        var boundaries = new Dictionary<string, string>
        {
            ["2026-08-12T00:00:00Z"] = "Maintenance break",
            ["2026-08-12T00:59:59Z"] = "Maintenance break",
            ["2026-08-12T01:00:00Z"] = "Overnight",
            ["2026-08-12T07:59:59Z"] = "Overnight",
            ["2026-08-12T08:00:00Z"] = "Pre-market",
            ["2026-08-12T13:29:59Z"] = "Pre-market",
            ["2026-08-12T13:30:00Z"] = "Regular",
            ["2026-08-12T19:59:59Z"] = "Regular",
            ["2026-08-12T20:00:00Z"] = "After-hours",
            ["2026-08-12T23:59:59Z"] = "After-hours",
            ["2026-08-15T00:00:00Z"] = "Closed",
            ["2026-08-17T00:59:59Z"] = "Closed",
            ["2026-08-17T01:00:00Z"] = "Overnight",
            ["2026-12-02T01:00:00Z"] = "Maintenance break",
            ["2026-12-02T02:00:00Z"] = "Overnight",
        };
        foreach (var (text, expected) in boundaries)
            Require(MarketHoursPolicy.TimeWindow(DateTimeOffset.Parse(text)) == expected, $"Scheduled session boundary incorrect at {text}.");

        var now = DateTimeOffset.UtcNow;
        var latest = now.AddMinutes(-1).ToUnixTimeSeconds();
        using var handler = new FixtureHandler(request =>
        {
            var uri = request.RequestUri!;
            if (uri.AbsolutePath.StartsWith("/v8/finance/chart/"))
            {
                Require(uri.Query.Contains("includePrePost=true"), "Yahoo intraday prices and candles must request extended hours.");
                return Json(JsonSerializer.Serialize(new
                {
                    chart = new
                    {
                        result = new[] { new
                        {
                            meta = new { regularMarketPrice = 90.0, regularMarketTime = latest - 3600 },
                            timestamp = Enumerable.Range(0, 30).Select(index => latest - (29 - index) * 60L).Append(latest + 3600).ToArray(),
                            indicators = new { quote = new[] { new
                            {
                                open = Enumerable.Range(0, 30).Select(index => 100.0 + index).Append(999.0).ToArray(),
                                high = Enumerable.Range(0, 30).Select(index => 101.0 + index).Append(999.0).ToArray(),
                                low = Enumerable.Range(0, 30).Select(index => 99.0 + index).Append(999.0).ToArray(),
                                close = Enumerable.Range(0, 30).Select(index => 100.0 + index).Append(999.0).ToArray(),
                                volume = Enumerable.Repeat(1000L, 31).ToArray(),
                            } } },
                        } },
                    },
                }));
            }
            if (uri.AbsolutePath == "/v7/finance/quote") return Json("""{"quoteResponse":{"result":[]}}""");
            if (uri.AbsolutePath == "/v1/finance/search") return Json("""{"news":[]}""");
            throw new InvalidOperationException("Unexpected Yahoo verification endpoint.");
        });
        using var http = new HttpClient(handler);
        var analysis = await new AnalysisService(http).AnalyzeAsync("MSFT", HorizonDefinition.All[0], CancellationToken.None);
        Require(analysis.Quote?.Price == 129.0 && analysis.Quote.Timestamp.ToUnixTimeSeconds() == latest,
            "The main Yahoo quote must use the newest observed extended-session close with its actual timestamp, not a future price or old regular close.");
        Require(analysis.Recommendation == Recommendation.Unavailable && analysis.Warnings.Any(warning => warning.Contains("future")),
            "Future candles must still block predictions even when the quote excludes future samples.");

        var maintenance = AnalysisService.ExtractExtendedSessionPrices(
            [new(DateTimeOffset.Parse("2026-08-12T00:30:00Z"), 505.0)], DateTimeOffset.Parse("2026-08-12T03:00:00Z"));
        Require(maintenance.Overnight is null && maintenance.AfterHours is null, "Maintenance samples must not be relabeled as overnight or after-hours.");

        var modelNow = DateTimeOffset.Parse("2026-08-12T06:00:00Z");
        var candles = Enumerable.Range(0, 30).Select(index =>
            new Candle(modelNow.AddMinutes(index - 30), 100 + index, 101 + index, 99 + index, 100 + index, 1000)).ToList();
        var modelAnalysis = new StockAnalyzerEngine().Analyze(new MarketSnapshot("MSFT", "Isolated fixture", modelNow, 1,
            new Quote("MSFT", 129, modelNow.AddMinutes(-1), "Isolated fixture"), candles), HorizonDefinition.All[0], modelNow);
        using var modelHandler = new FixtureHandler(request =>
        {
            var body = request.Content!.ReadAsStringAsync().GetAwaiter().GetResult();
            using var document = JsonDocument.Parse(body);
            var prompt = document.RootElement.GetProperty("prompt").GetString()!;
            Require(prompt.Contains("maintenance break 5-6 PM") && prompt.Contains("possibilities, not observed evidence") &&
                    prompt.Contains("Institutional execution") && prompt.Contains("liquidity and spreads are unmeasured"),
                "Local reviews must receive the planned schedule, all behavioral scenarios, and actual analysis limitations.");
            return Json(JsonSerializer.Serialize(new { response = """{"recommendation":"HOLD","low":120,"high":135,"rationale":"Test fixture.","guidance":"Day trader: confirm the setup with fresh evidence and review liquidity risk."}""" }));
        });
        using var modelHttp = new HttpClient(modelHandler);
        var ollama = new OllamaClient(modelHttp, () => modelNow);
        await ollama.ReviewAsync("http://127.0.0.1:11434", "isolated-fixture", modelAnalysis, CancellationToken.None);
        var rejected = false;
        try
        {
            await ollama.ReviewAsync("http://127.0.0.1:11434", "isolated-fixture",
                modelAnalysis with { LastDataTimestamp = modelNow.AddMinutes(-16) }, CancellationToken.None);
        }
        catch (InvalidOperationException error) when (error.Message.Contains("no longer current")) { rejected = true; }
        Require(rejected && modelHandler.RequestCount == 1, "Stale overnight evidence must block a model request.");
    }

    private static HttpResponseMessage Json(string body) => new(HttpStatusCode.OK) { Content = new StringContent(body) };
    private static void Require(bool condition, string message) { if (!condition) throw new InvalidOperationException(message); }

    private sealed class FixtureHandler(Func<HttpRequestMessage, HttpResponseMessage> respond) : HttpMessageHandler
    {
        public int RequestCount { get; private set; }
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            RequestCount++;
            return Task.FromResult(respond(request));
        }
    }
}
