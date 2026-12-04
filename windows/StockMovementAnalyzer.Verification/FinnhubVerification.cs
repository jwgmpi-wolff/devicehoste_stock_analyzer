using System.Net;
using System.Net.Http;
using System.Text.Json;
using StockMovementAnalyzer.Windows;

internal static class FinnhubVerification
{
    private const string TestKey = "isolated-test-key";

    public static async Task RunAsync(string root)
    {
        var now = DateTimeOffset.UtcNow;
        var timestamp = now.AddMinutes(-2).ToUnixTimeSeconds();
        using var handler = new FixtureHandler(request =>
        {
            Require(request.RequestUri!.Host == "finnhub.io", "Selected Finnhub endpoint must never call Yahoo.");
            Require(!request.RequestUri.Query.Contains(TestKey) && !request.RequestUri.Query.Contains("token="),
                "API credentials must never be embedded in URLs.");
            Require(request.Headers.GetValues("X-Finnhub-Token").Single() == TestKey, "Finnhub must authenticate using the token header.");
            return request.RequestUri.AbsolutePath switch
            {
                "/api/v1/quote" => Json($$"""{"c":101.0,"t":{{timestamp}}}"""),
                "/api/v1/stock/candle" => Json(JsonSerializer.Serialize(new
                {
                    s = "ok", t = Enumerable.Range(0, 30).Select(index => timestamp - (29 - index) * 60L).ToArray(),
                    o = Enumerable.Repeat(100, 30), h = Enumerable.Repeat(102, 30), l = Enumerable.Repeat(99, 30),
                    c = Enumerable.Repeat(101, 30), v = Enumerable.Repeat(1000, 30),
                })),
                "/api/v1/company-news" => Json($$"""[{"headline":"Test growth event","source":"Isolated fixture","datetime":{{timestamp}},"url":"https://example.com/event?tracking=value"}]"""),
                _ => throw new InvalidOperationException("Unexpected endpoint."),
            };
        });
        using var client = new HttpClient(handler);
        var provider = new FinnhubMarketDataProvider(client, TestKey, () => now);
        var quote = await provider.GetQuoteAsync("MSFT", CancellationToken.None);
        Require(quote.Provider == "Finnhub" && quote.Price == 101 && quote.AfterHoursPrice is null,
            "Finnhub quote provenance must be retained without inventing extended sessions.");
        var candles = await provider.GetCandlesAsync("MSFT", 1, 1440, CancellationToken.None);
        Require(candles.Count == 30 && candles[0].Volume == 1000, "Finnhub OHLCV response must be decoded.");
        var news = await provider.GetNewsAsync("MSFT", CancellationToken.None);
        Require(news.Provider == "Finnhub" && news.Items.Single().Url == "https://example.com/event",
            "Finnhub events must retain source timestamps and remove tracking query strings.");
        var historyPath = Path.Combine(root, "finnhub-history.jsonl");
        var service = new AnalysisService(client, TestKey, new MarketHistoryStore(historyPath), useFinnhub: true);
        var analysis = await service.AnalyzeAsync("MSFT", HorizonDefinition.All[0], CancellationToken.None);
        Require(analysis.Provider == "Finnhub" && File.ReadAllText(historyPath).Contains("\"provider\":\"Finnhub\""),
            "Selected Finnhub data must flow through technical analysis and persisted training history.");
        using (var offline = new HttpClient(new FixtureHandler(_ => new(HttpStatusCode.ServiceUnavailable))))
        {
            var saved = await new AnalysisService(offline, TestKey, new MarketHistoryStore(historyPath), useFinnhub: true)
                .AnalyzeAsync("MSFT", HorizonDefinition.All[0], CancellationToken.None);
            Require(saved.HistoricalAsOf is not null && saved.ProjectedPriceRange is not null &&
                    saved.Warnings.Any(warning => warning.Contains("Live analysis unavailable")),
                "Provider outages must use clearly labeled saved-price analysis when enough same-provider history exists.");
        }
        using (var quoteFailure = new HttpClient(new FixtureHandler(request =>
               request.RequestUri!.AbsolutePath.EndsWith("/quote") ? new(HttpStatusCode.ServiceUnavailable) :
               request.RequestUri.AbsolutePath.EndsWith("/stock/candle") ? Json(JsonSerializer.Serialize(new
               {
                   s = "ok", t = Enumerable.Range(0, 30).Select(index => timestamp - (29 - index) * 60L).ToArray(),
                   o = Enumerable.Repeat(100, 30), h = Enumerable.Repeat(102, 30), l = Enumerable.Repeat(99, 30),
                   c = Enumerable.Repeat(101, 30), v = Enumerable.Repeat(1000, 30),
               })) : Json("[]"))))
        {
            var coldHistory = new MarketHistoryStore(Path.Combine(root, "quote-failure-history.jsonl"));
            var saved = await new AnalysisService(quoteFailure, TestKey, coldHistory, useFinnhub: true)
                .AnalyzeAsync("MSFT", HorizonDefinition.All[0], CancellationToken.None);
            Require(saved.HistoricalAsOf is not null && coldHistory.Describe("MSFT", "Finnhub").Contains("30 one-minute bars"),
                "A failed quote must not discard successfully collected completed prices.");
        }
        var count = handler.RequestCount;
        await ExpectFailure(() => new FinnhubMarketDataProvider(client, "").GetQuoteAsync("MSFT", CancellationToken.None), "API key");
        Require(count == handler.RequestCount, "Missing credentials must fail before network access.");

        foreach (var (status, message) in new[] { (HttpStatusCode.Unauthorized, "401"), (HttpStatusCode.Forbidden, "entitlements"),
                     (HttpStatusCode.TooManyRequests, "429") })
        {
            using var deniedHandler = new FixtureHandler(_ => new HttpResponseMessage(status) { Content = new StringContent(TestKey) });
            using var denied = new HttpClient(deniedHandler);
            await ExpectFailure(() => new FinnhubMarketDataProvider(denied, TestKey).GetQuoteAsync("MSFT", CancellationToken.None), message);
        }
        foreach (var payload in new[] { """{"s":"no_data"}""", """{"s":"ok","t":[1],"o":[],"h":[],"l":[],"c":[],"v":[]}""" })
        {
            using var badHandler = new FixtureHandler(_ => Json(payload));
            using var bad = new HttpClient(badHandler);
            await ExpectFailure(() => new FinnhubMarketDataProvider(bad, TestKey).GetCandlesAsync("MSFT", 1, 120, CancellationToken.None),
                payload.Contains("no_data") ? "no candle data" : "mismatched");
        }
    }

    private static async Task ExpectFailure(Func<Task> action, string message)
    {
        try { await action(); }
        catch (Exception error) when (error is HttpRequestException or InvalidOperationException)
        {
            Require(error.Message.Contains(message, StringComparison.OrdinalIgnoreCase) && !error.ToString().Contains(TestKey),
                "Finnhub failures must be actionable without exposing credentials or response bodies.");
            return;
        }
        throw new InvalidOperationException("Expected explicit Finnhub failure.");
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
