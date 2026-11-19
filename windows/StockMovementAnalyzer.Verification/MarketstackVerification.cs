using System.Globalization;
using System.Net;
using System.Net.Http;
using System.Text.Json;
using StockMovementAnalyzer.Windows;

internal static class MarketstackVerification
{
    private const string TestKey = "isolated-marketstack-test-key";

    public static async Task RunAsync(string root)
    {
        var now = DateTimeOffset.UtcNow;
        var rows = Enumerable.Range(1, 30).Select(index => new
        {
            symbol = "MSFT", date = now.AddDays(-index).ToString("yyyy-MM-dd'T'00:00:00+0000", CultureInfo.InvariantCulture),
            open = 100.0 + index, high = 102.0 + index, low = 99.0 + index, close = 101.0 + index, volume = 1000.0m,
        }).ToArray();
        var payload = JsonSerializer.Serialize(new { pagination = new { count = rows.Length, total = rows.Length, offset = 0 }, data = rows });
        using var handler = new FixtureHandler(request =>
        {
            Require(request.RequestUri!.Host == "api.marketstack.com" && request.RequestUri.AbsolutePath == "/v2/eod",
                "Marketstack must use its v2 EOD endpoint, never Finnhub or Yahoo.");
            Require(request.RequestUri.Query.Contains("access_key=" + TestKey) && !request.Headers.Contains("X-Finnhub-Token"),
                "Marketstack must use its own authentication convention.");
            Require(request.RequestUri.Query.Contains("limit=1000") && request.RequestUri.Query.Contains("date_from="),
                "EOD requests must bound dates and request the complete six-month daily history.");
            return Json(payload);
        });
        using var client = new HttpClient(handler);
        var provider = new MarketstackMarketDataProvider(client, TestKey, () => now);
        var snapshot = await provider.GetSnapshotAsync("MSFT", CancellationToken.None);
        Require(snapshot.Candles.Count == 30 && snapshot.IntervalMinutes == 1440 && snapshot.Quote?.Provider == "Marketstack EOD",
            "Marketstack must decode real daily candles, preserve provenance, and derive its EOD quote from the same data.");
        Require(snapshot.Quote!.Timestamp == snapshot.Candles.Max(candle => candle.Timestamp) &&
                snapshot.Candles.All(candle => candle.Volume == 1000),
            "Marketstack daily dates must remain source dates; decimal integral volumes must decode without fabrication.");
        var path = Path.Combine(root, "marketstack-history.jsonl");
        var analysisService = new AnalysisService(client, history: new MarketHistoryStore(path),
            useMarketstack: true, marketstackApiKey: TestKey);
        var calls = handler.RequestCount;
        var daily = HorizonDefinition.All.First(horizon => horizon.IsDaily);
        var result = await analysisService.AnalyzeAsync("MSFT", daily, CancellationToken.None);
        Require(handler.RequestCount == calls + 1, "Quote and candles must share one Marketstack request per refresh.");
        Require(result.Provider == "Marketstack EOD" && result.News is null && result.Recommendation != Recommendation.Unavailable,
            "Daily Marketstack evidence must generate validated technical analysis without invented news.");
        Require(File.ReadAllLines(path).All(line => line.Contains("\"provider\":\"Marketstack EOD\"")),
            "Saved training history must retain the actual Marketstack source.");
        calls = handler.RequestCount;
        await ExpectFailure(() => analysisService.AnalyzeAsync("MSFT", HorizonDefinition.All[0], CancellationToken.None), "not intraday");
        Require(handler.RequestCount == calls, "Unsupported intraday horizons must fail before spending a Marketstack request.");
        Require((await analysisService.BackfillAsync("MSFT", CancellationToken.None))?.Contains("does not collect news") == true,
            "Backfill must disclose unavailable event coverage.");
        await ExpectFailure(() => new MarketstackMarketDataProvider(client, "").GetSnapshotAsync("MSFT", CancellationToken.None), "access key");

        using (var partialClient = new HttpClient(new FixtureHandler(_ => Json(payload.Replace("\"open\":101", "\"open\":null")))))
        {
            var partialPath = Path.Combine(root, "marketstack-partial-history.jsonl");
            var partialService = new AnalysisService(partialClient, history: new MarketHistoryStore(partialPath),
                useMarketstack: true, marketstackApiKey: TestKey);
            var partial = await partialService.AnalyzeAsync("MSFT", daily, CancellationToken.None);
            Require(partial.Warnings.Any(warning => warning.Contains("1 daily records")) &&
                    partial.Recommendation != Recommendation.Unavailable,
                "Incomplete OHLC rows must be excluded without fabricated prices and partial coverage must be visible.");
            var saved = File.ReadAllLines(partialPath);
            Require(saved.Length == 29 && saved.All(line => line.Contains("\"coverageWarning\":\"Marketstack coverage is partial")),
                "Partial coverage must survive history persistence and training exports.");
            Require((await partialService.BackfillAsync("MSFT", CancellationToken.None))?.Contains("coverage is partial") == true,
                "Backfill must disclose partial price coverage as well as unavailable events.");
        }

        foreach (var (status, fragment) in new[] { (HttpStatusCode.Unauthorized, "401"), (HttpStatusCode.Forbidden, "403"),
                     (HttpStatusCode.TooManyRequests, "429") })
        {
            using var failure = new HttpClient(new FixtureHandler(_ => new(status) { Content = new StringContent(TestKey) }));
            await ExpectFailure(() => new MarketstackMarketDataProvider(failure, TestKey).GetSnapshotAsync("MSFT", CancellationToken.None), fragment);
        }
        foreach (var (body, fragment) in new[]
        {
            (JsonSerializer.Serialize(new { error = new { code = "invalid_access_key", message = TestKey } }), "dashboard"),
            (JsonSerializer.Serialize(new { error = new { code = "function_access_restricted", message = TestKey } }), "plan"),
            (payload.Replace("\"total\":30", "\"total\":31"), "incomplete"),
            (payload.Replace("\"open\":101", "\"open\":-1"), "OHLC"),
            (payload.Replace("\"close\":", "\"unavailable_close\":"), "no completed"),
            (payload.Replace("\"MSFT\"", "\"OTHER\""), "symbol"),
            (TestKey, "malformed"),
        })
        {
            using var failure = new HttpClient(new FixtureHandler(_ => Json(body)));
            await ExpectFailure(() => new MarketstackMarketDataProvider(failure, TestKey, () => now).GetSnapshotAsync("MSFT", CancellationToken.None), fragment);
        }
        var store = new AppStore(Path.Combine(root, "marketstack-settings.json"));
        var settings = store.Load() with { MarketDataProvider = "Marketstack", MarketstackApiKey = TestKey, FinnhubApiKey = "different-test-key" };
        store.Save(settings);
        var restored = store.Load();
        Require(restored.MarketDataProvider == "Marketstack" && restored.MarketstackApiKey == TestKey &&
                restored.FinnhubApiKey == "different-test-key", "Marketstack selection and key must persist separately from Finnhub.");
    }

    private static async Task ExpectFailure(Func<Task> action, string message)
    {
        try { await action(); }
        catch (Exception error) when (error is InvalidOperationException or HttpRequestException)
        {
            Require(error.Message.Contains(message, StringComparison.OrdinalIgnoreCase) && !error.ToString().Contains(TestKey),
                "Marketstack errors must explain the failure without leaking access keys, URLs, or response bodies.");
            return;
        }
        throw new InvalidOperationException("Expected explicit Marketstack failure.");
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
