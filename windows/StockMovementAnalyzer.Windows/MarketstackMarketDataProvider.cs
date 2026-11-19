using System.Globalization;
using System.Net;
using System.Net.Http;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace StockMovementAnalyzer.Windows;

public sealed class MarketstackMarketDataProvider(HttpClient httpClient, string? apiKey, Func<DateTimeOffset>? clock = null)
{
    public const string Endpoint = "https://api.marketstack.com/v2";
    public const string Name = "Marketstack EOD";
    public const string CoverageWarning =
        "Marketstack end-of-day prices are not live intraday quotes. This adapter does not collect news/events; import sourced events separately.";

    public async Task<MarketSnapshot> GetSnapshotAsync(string symbol, CancellationToken cancellationToken)
    {
        if (!Regex.IsMatch(symbol, "^[A-Z0-9.-]{1,10}$")) throw new ArgumentException("Enter a supported ticker symbol.");
        if (string.IsNullOrWhiteSpace(apiKey) || apiKey.Any(char.IsControl))
            throw new InvalidOperationException("Marketstack requires its own access key. Do not use a Finnhub key.");
        var now = (clock ?? (() => DateTimeOffset.UtcNow))();
        var from = now.UtcDateTime.Date.AddDays(-180);
        var providerSymbol = symbol.Replace('.', '-');
        var fromDate = from.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
        var toDate = now.UtcDateTime.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
        var path = $"{Endpoint}/eod?symbols={Uri.EscapeDataString(providerSymbol)}&date_from={fromDate}" +
                   $"&date_to={toDate}&sort=ASC&limit=1000&access_key={Uri.EscapeDataString(apiKey.Trim())}";
        using var request = new HttpRequestMessage(HttpMethod.Get, path);
        request.Headers.Accept.ParseAdd("application/json");
        HttpResponseMessage response;
        try { response = await httpClient.SendAsync(request, cancellationToken); }
        catch (HttpRequestException) { throw new HttpRequestException("Marketstack could not be reached. Request details are redacted."); }
        using (response)
        {
            if (!response.IsSuccessStatusCode)
                throw new HttpRequestException(ErrorMessage(response.StatusCode, null));
            JsonDocument document;
            try { document = JsonDocument.Parse(await response.Content.ReadAsStringAsync(cancellationToken)); }
            catch (JsonException) { throw new InvalidOperationException("Marketstack returned malformed JSON. Response details are redacted."); }
            using (document)
            {
                var root = document.RootElement;
                if (root.ValueKind != JsonValueKind.Object)
                    throw new InvalidOperationException("Marketstack returned an invalid response shape.");
                if (root.TryGetProperty("error", out var error))
                {
                    var code = error.ValueKind == JsonValueKind.Object && error.TryGetProperty("code", out var value) &&
                               value.ValueKind == JsonValueKind.String ? value.GetString() : null;
                    throw new InvalidOperationException(ErrorMessage(response.StatusCode, code));
                }
                if (!root.TryGetProperty("data", out var data) || data.ValueKind != JsonValueKind.Array ||
                    !root.TryGetProperty("pagination", out var pagination) || pagination.ValueKind != JsonValueKind.Object ||
                    !Integer(pagination, "count", out var count) || !Integer(pagination, "total", out var total) ||
                    !Integer(pagination, "offset", out var offset) || count != data.GetArrayLength() || offset != 0 ||
                    total < count || count < 0)
                    throw new InvalidOperationException("Marketstack returned invalid history data or pagination.");
                if (total > count)
                    throw new InvalidOperationException("Marketstack returned incomplete paginated history. Narrow the date range before analysis; no partial dataset was substituted.");
                var collectedAt = (clock ?? (() => DateTimeOffset.UtcNow))();
                var candles = new List<Candle>();
                var missingPrices = 0;
                foreach (var item in data.EnumerateArray())
                {
                    if (item.ValueKind != JsonValueKind.Object ||
                        !item.TryGetProperty("symbol", out var ticker) || ticker.ValueKind != JsonValueKind.String ||
                        !string.Equals(ticker.GetString(), providerSymbol, StringComparison.OrdinalIgnoreCase) ||
                        !item.TryGetProperty("date", out var date) || date.ValueKind != JsonValueKind.String ||
                        !Regex.IsMatch(date.GetString() ?? "", @"(Z|[+-]\d{2}:?\d{2})$") ||
                        !DateTimeOffset.TryParse(date.GetString(), CultureInfo.InvariantCulture, DateTimeStyles.None, out var timestamp))
                        throw new InvalidOperationException("Marketstack returned an invalid symbol or source timestamp.");
                    if (timestamp < new DateTimeOffset(from, TimeSpan.Zero) || timestamp.AddDays(1) > collectedAt)
                        continue;
                    if (new[] { "open", "high", "low", "close" }.Any(name =>
                            !item.TryGetProperty(name, out var price) || price.ValueKind == JsonValueKind.Null))
                    {
                        missingPrices++;
                        continue;
                    }
                    double Price(string name)
                    {
                        if (!item.TryGetProperty(name, out var price) || price.ValueKind != JsonValueKind.Number ||
                            !price.TryGetDouble(out var value) || !double.IsFinite(value) || value <= 0)
                            throw new InvalidOperationException("Marketstack returned an unavailable or invalid OHLC price.");
                        return value;
                    }
                    long? volume = null;
                    if (item.TryGetProperty("volume", out var amount) && amount.ValueKind != JsonValueKind.Null)
                    {
                        if (amount.ValueKind != JsonValueKind.Number || !amount.TryGetDecimal(out var number) ||
                            number < 0 || number > long.MaxValue || decimal.Truncate(number) != number)
                            throw new InvalidOperationException("Marketstack returned invalid candle volume.");
                        volume = (long)number;
                    }
                    var candle = new Candle(timestamp.ToUniversalTime(), Price("open"), Price("high"), Price("low"), Price("close"), volume);
                    if (candle.Low > Math.Min(candle.Open, candle.Close) || candle.High < Math.Max(candle.Open, candle.Close))
                        throw new InvalidOperationException("Marketstack returned invalid OHLC bounds.");
                    candles.Add(candle);
                }
                candles = candles.OrderBy(candle => candle.Timestamp).ToList();
                if (candles.Count == 0) throw new InvalidOperationException("Marketstack returned no completed daily prices for this symbol and range.");
                if (candles.Select(candle => candle.Timestamp).Distinct().Count() != candles.Count)
                    throw new InvalidOperationException("Marketstack returned ambiguous duplicate daily prices.");
                var latest = candles[^1];
                return new MarketSnapshot(symbol, Name, collectedAt, 1440,
                    new Quote(symbol, latest.Close, latest.Timestamp, Name), candles, NewsWarning: CoverageWarning,
                    DataWarning: missingPrices == 0 ? null :
                        $"Marketstack coverage is partial: {missingPrices} daily records with missing OHLC prices were excluded. No missing prices were filled; horizons use complete observed bars.");
            }
        }
    }

    private static bool Integer(JsonElement parent, string name, out long value)
    {
        value = 0;
        return parent.TryGetProperty(name, out var item) && item.ValueKind == JsonValueKind.Number && item.TryGetInt64(out value);
    }

    private static string ErrorMessage(HttpStatusCode status, string? code) => code switch
    {
        "invalid_access_key" or "missing_access_key" or "inactive_user" =>
            "Marketstack rejected the access key. Enter an active key from the Marketstack dashboard, not Finnhub.",
        "function_access_restricted" or "https_access_restricted" =>
            "Marketstack denied this endpoint for the account plan. Check your subscription and EOD access; HTTPS is required.",
        "usage_limit_reached" or "rate_limit_reached" =>
            "Marketstack request quota or rate limit reached. Keep automatic refresh off and check dashboard usage.",
        _ => status switch
        {
            HttpStatusCode.Unauthorized => "Marketstack rejected the access key (401). Check the Marketstack dashboard.",
            HttpStatusCode.Forbidden => "Marketstack access denied (403). Check your key, plan, and endpoint permissions.",
            HttpStatusCode.TooManyRequests => "Marketstack request quota or rate limit reached (429). Check dashboard usage.",
            HttpStatusCode.OK => "Marketstack reported a provider error. Check account access and symbol; response details are redacted.",
            _ => $"Marketstack returned HTTP {(int)status}. Request and response details are redacted.",
        },
    };
}
