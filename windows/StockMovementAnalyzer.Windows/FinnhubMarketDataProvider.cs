using System.Globalization;
using System.Net;
using System.Net.Http;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace StockMovementAnalyzer.Windows;

public sealed class FinnhubMarketDataProvider(HttpClient httpClient, string? apiKey, Func<DateTimeOffset>? clock = null)
{
    public const string Endpoint = "https://finnhub.io/api/v1";
    public const string Name = "Finnhub";
    private DateTimeOffset Now => (clock ?? (() => DateTimeOffset.UtcNow))();

    public async Task<Quote> GetQuoteAsync(string symbol, CancellationToken cancellationToken)
    {
        using var document = await GetAsync($"/quote?symbol={Encode(symbol)}", cancellationToken);
        var root = document.RootElement;
        if (root.ValueKind != JsonValueKind.Object || !root.TryGetProperty("c", out var price) || !price.TryGetDouble(out var value) || !double.IsFinite(value) || value <= 0 ||
            !root.TryGetProperty("t", out var time) || !time.TryGetInt64(out var timestamp) || timestamp <= 0)
            throw new InvalidOperationException("Finnhub returned no valid timestamped quote for this symbol.");
        return new Quote(symbol, value, DateTimeOffset.FromUnixTimeSeconds(timestamp), Name);
    }

    public async Task<IReadOnlyList<Candle>> GetCandlesAsync(string symbol, int intervalMinutes, int rangeMinutes,
        CancellationToken cancellationToken)
    {
        if (intervalMinutes is not (1 or 1440) || rangeMinutes <= 0) throw new ArgumentException("Unsupported Finnhub candle range or interval.");
        var to = Now.ToUnixTimeSeconds();
        var from = to - rangeMinutes * 60L;
        var resolution = intervalMinutes == 1440 ? "D" : "1";
        using var document = await GetAsync($"/stock/candle?symbol={Encode(symbol)}&resolution={resolution}&from={from}&to={to}", cancellationToken);
        var root = document.RootElement;
        if (root.ValueKind != JsonValueKind.Object) throw new InvalidOperationException("Finnhub returned an invalid candle response.");
        var status = root.TryGetProperty("s", out var state) && state.ValueKind == JsonValueKind.String ? state.GetString() : null;
        if (status == "no_data") throw new InvalidOperationException("Finnhub returned no candle data for this symbol and time range.");
        var fields = new[] { "t", "o", "h", "l", "c", "v" };
        if (status != "ok" || fields.Any(field => !root.TryGetProperty(field, out var values) || values.ValueKind != JsonValueKind.Array))
            throw new InvalidOperationException("Finnhub returned an invalid candle response.");
        var count = root.GetProperty("t").GetArrayLength();
        if (count == 0 || fields.Any(field => root.GetProperty(field).GetArrayLength() != count))
            throw new InvalidOperationException("Finnhub candle arrays are empty or have mismatched lengths.");
        var candles = new List<Candle>();
        for (var index = 0; index < count; index++)
        {
            double Price(string field)
            {
                var price = root.GetProperty(field)[index];
                if (!price.TryGetDouble(out var value) || !double.IsFinite(value) || value <= 0)
                    throw new InvalidOperationException("Finnhub returned an invalid OHLC candle price.");
                return value;
            }
            if (!root.GetProperty("t")[index].TryGetInt64(out var timestamp) || timestamp <= 0 ||
                !root.GetProperty("v")[index].TryGetInt64(out var volume) || volume < 0)
                throw new InvalidOperationException("Finnhub returned an invalid candle timestamp or volume.");
            var candle = new Candle(DateTimeOffset.FromUnixTimeSeconds(timestamp), Price("o"), Price("h"), Price("l"), Price("c"), volume);
            if (candle.Low > Math.Min(candle.Open, candle.Close) || candle.High < Math.Max(candle.Open, candle.Close))
                throw new InvalidOperationException("Finnhub candle OHLC bounds were invalid.");
            candles.Add(candle);
        }
        return candles;
    }

    public async Task<NewsSentimentBatch> GetNewsAsync(string symbol, CancellationToken cancellationToken)
    {
        var now = Now;
        var from = now.AddDays(-7).ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
        var to = now.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
        using var document = await GetAsync($"/company-news?symbol={Encode(symbol)}&from={from}&to={to}", cancellationToken);
        if (document.RootElement.ValueKind != JsonValueKind.Array)
            throw new InvalidOperationException("Finnhub returned an invalid news response.");
        var items = new List<TimestampedSentiment>();
        foreach (var article in document.RootElement.EnumerateArray())
        {
            if (article.ValueKind != JsonValueKind.Object) continue;
            if (!article.TryGetProperty("datetime", out var time) || !time.TryGetInt64(out var timestamp) || timestamp <= 0) continue;
            var headline = Text(article, "headline");
            var source = Text(article, "source");
            if (string.IsNullOrWhiteSpace(headline) || string.IsNullOrWhiteSpace(source)) continue;
            var url = Uri.TryCreate(Text(article, "url"), UriKind.Absolute, out var uri) && uri.Scheme == "https" && uri.UserInfo.Length == 0
                ? uri.GetLeftPart(UriPartial.Path) : null;
            items.Add(new TimestampedSentiment(HeadlineSentimentScorer.Score(headline), source,
                DateTimeOffset.FromUnixTimeSeconds(timestamp), headline, url, "Deterministic headline lexicon"));
        }
        return new NewsSentimentBatch(Name, Now, items);
    }

    private async Task<JsonDocument> GetAsync(string path, CancellationToken cancellationToken)
    {
        if (string.IsNullOrWhiteSpace(apiKey) || apiKey.Any(character => char.IsControl(character)))
            throw new InvalidOperationException("Finnhub requires a valid API key. Enter it in the Finnhub key field.");
        using var request = new HttpRequestMessage(HttpMethod.Get, Endpoint + path);
        request.Headers.Add("X-Finnhub-Token", apiKey.Trim());
        request.Headers.Accept.ParseAdd("application/json");
        HttpResponseMessage response;
        try { response = await httpClient.SendAsync(request, cancellationToken); }
        catch (HttpRequestException) { throw new HttpRequestException("Finnhub could not be reached. Check the network connection."); }
        using (response)
        {
            if (!response.IsSuccessStatusCode)
                throw new HttpRequestException(response.StatusCode switch
                {
                    HttpStatusCode.Unauthorized => "Finnhub rejected the API key (401). Check the saved key.",
                    HttpStatusCode.Forbidden => "Finnhub access denied (403). Check your key, plan, and exchange/candle entitlements.",
                    HttpStatusCode.TooManyRequests => "Finnhub rate limit reached (429). Retry later or reduce the watchlist.",
                    _ => $"Finnhub returned HTTP {(int)response.StatusCode}. No replacement market values were generated.",
                });
            JsonDocument document;
            try { document = JsonDocument.Parse(await response.Content.ReadAsStringAsync(cancellationToken)); }
            catch (JsonException) { throw new InvalidOperationException("Finnhub returned malformed JSON."); }
            if (document.RootElement.ValueKind == JsonValueKind.Object && document.RootElement.TryGetProperty("error", out _))
            {
                document.Dispose();
                throw new InvalidOperationException("Finnhub reported a provider error. Check account access and the requested symbol.");
            }
            if (document.RootElement.ValueKind is not (JsonValueKind.Object or JsonValueKind.Array))
            {
                document.Dispose();
                throw new InvalidOperationException("Finnhub returned an invalid response shape.");
            }
            return document;
        }
    }

    private static string? Text(JsonElement parent, string name) =>
        parent.TryGetProperty(name, out var value) && value.ValueKind == JsonValueKind.String ? value.GetString() : null;

    private static string Encode(string symbol) => Regex.IsMatch(symbol, "^[A-Z0-9.-]{1,10}$")
        ? Uri.EscapeDataString(symbol) : throw new ArgumentException("Enter a supported ticker symbol.");
}
