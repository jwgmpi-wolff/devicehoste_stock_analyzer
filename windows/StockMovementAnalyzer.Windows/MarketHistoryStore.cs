using System.IO;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace StockMovementAnalyzer.Windows;

public sealed record HistoryEntry(
    int SchemaVersion, string Kind, string Symbol, string Provider,
    DateTimeOffset Timestamp, DateTimeOffset AvailableAt, DateTimeOffset CollectedAt,
    int IntervalMinutes = 0, double? Open = null, double? High = null, double? Low = null,
    double? Close = null, long? Volume = null, string? Headline = null, string? Source = null, string? Url = null,
    string? CoverageWarning = null)
{
    [System.Text.Json.Serialization.JsonIgnore]
    public string Key => JsonSerializer.Serialize(new object?[]
        { Kind, Symbol, Provider, IntervalMinutes, Timestamp.ToUnixTimeMilliseconds(), Source, Headline });

    public void Validate()
    {
        if (CoverageWarning?.Length > 4000) throw new InvalidDataException("History coverage warning is too long.");
        if (SchemaVersion != 1 || !Regex.IsMatch(Symbol, "^[A-Z0-9.-]{1,10}$") ||
            string.IsNullOrWhiteSpace(Provider) || Timestamp < DateTimeOffset.UnixEpoch || Timestamp > AvailableAt || AvailableAt > CollectedAt ||
            CollectedAt > DateTimeOffset.UtcNow)
            throw new InvalidDataException("Invalid history schema, symbol, provenance, or timestamps.");
        if (Kind == "candle")
        {
            if (IntervalMinutes is not (1 or 1440) || AvailableAt < Timestamp.AddMinutes(IntervalMinutes) ||
                new[] { Open, High, Low, Close }.Any(value => value is null || !double.IsFinite(value.Value) || value <= 0) ||
                Low > Math.Min(Open!.Value, Close!.Value) || High < Math.Max(Open.Value, Close.Value) ||
                Low > High || Volume < 0)
                throw new InvalidDataException("Invalid completed OHLCV history candle.");
        }
        else if (Kind != "event" || string.IsNullOrWhiteSpace(Headline) || string.IsNullOrWhiteSpace(Source) ||
                 Headline.Length > 2000 || Source.Length > 300)
            throw new InvalidDataException("Invalid timestamped history event.");
        if (Url is not null && (!Uri.TryCreate(Url, UriKind.Absolute, out var uri) ||
                               uri.Scheme != "https" || uri.UserInfo.Length != 0 || uri.Query.Length != 0))
            throw new InvalidDataException("History URLs must be public HTTPS links without credentials or query strings.");
    }
}

public sealed class MarketHistoryStore(string path)
{
    private static readonly JsonSerializerOptions Options = new(JsonSerializerDefaults.Web);
    private readonly object gate = new();
    public string Path { get; } = path;

    public void Save(MarketSnapshot snapshot)
    {
        var records = snapshot.Candles
            .Where(candle => candle.Timestamp.AddMinutes(snapshot.IntervalMinutes) <= snapshot.RetrievedAt)
            .Select(candle => new HistoryEntry(1, "candle", snapshot.Symbol, snapshot.Provider,
                candle.Timestamp, candle.Timestamp.AddMinutes(snapshot.IntervalMinutes), snapshot.RetrievedAt,
                snapshot.IntervalMinutes, candle.Open, candle.High, candle.Low, candle.Close, candle.Volume,
                CoverageWarning: snapshot.DataWarning)).ToList();
        if (snapshot.News is { } news)
            records.AddRange(news.Items.Where(item => item.PublishedAt <= news.RetrievedAt).Select(item =>
                new HistoryEntry(1, "event", snapshot.Symbol, news.Provider, item.PublishedAt, news.RetrievedAt,
                    news.RetrievedAt, Headline: item.Headline, Source: item.Source,
                    Url: PublicUrl(item.Url))));
        Append(records);
    }

    public int Import(string source) => File.Exists(source) ? Append(Read(source)) : throw new FileNotFoundException("History import file was not found.");

    public int Append(IEnumerable<HistoryEntry> entries)
    {
        var incoming = entries.ToList();
        foreach (var entry in incoming) entry.Validate();
        lock (gate)
        {
            var keys = Read(Path).Select(entry => entry.Key).ToHashSet(StringComparer.Ordinal);
            var added = incoming.Where(entry => keys.Add(entry.Key)).ToList();
            Directory.CreateDirectory(System.IO.Path.GetDirectoryName(System.IO.Path.GetFullPath(Path))!);
            using var writer = new StreamWriter(Path, append: true, new UTF8Encoding(false));
            foreach (var entry in added) writer.WriteLine(JsonSerializer.Serialize(entry, Options));
            return added.Count;
        }
    }

    public void Export(string destination)
    {
        lock (gate)
        {
            if (!File.Exists(Path)) throw new InvalidOperationException("No history saved yet. Refresh or backfill first.");
            File.Copy(Path, destination, overwrite: true);
        }
    }

    public string Context(string symbol, int intervalMinutes, DateTimeOffset now, string? provider = null)
    {
        lock (gate)
        {
            var candles = Read(Path).Where(entry => entry.Symbol == symbol && entry.Kind == "candle" &&
                entry.IntervalMinutes == intervalMinutes && entry.AvailableAt <= now && (provider is null || entry.Provider == provider))
                .OrderBy(entry => entry.Timestamp).TakeLast(30);
            return string.Join("\n", candles.Select(entry =>
                JsonSerializer.Serialize(new { timestamp = entry.Timestamp, availableAt = entry.AvailableAt, intervalMinutes = entry.IntervalMinutes, open = entry.Open, high = entry.High,
                    low = entry.Low, close = entry.Close, volume = entry.Volume, provider = entry.Provider }, Options)));
        }
    }

    public string Describe(string symbol, string provider)
    {
        lock (gate)
        {
            var candles = Read(Path).Where(entry => entry.Kind == "candle" && entry.Symbol == symbol && entry.Provider == provider).ToList();
            var first = candles.Count == 0 ? "none" : candles.Min(entry => entry.Timestamp).ToString("O");
            var last = candles.Count == 0 ? "none" : candles.Max(entry => entry.Timestamp).ToString("O");
            return $"Saved price history: {symbol} ({provider})\n" +
                $"{candles.Count(entry => entry.IntervalMinutes == 1)} one-minute bars; {candles.Count(entry => entry.IntervalMinutes == 1440)} daily bars.\n" +
                $"Source coverage: {first} to {last}.\n" +
                "Completed OHLCV is retained for export and local training. Dataset readiness still requires sufficient consecutive samples and future labels. Refresh/backfill collects more; model predictions are not training labels.";
        }
    }

    public AnalysisResult? AnalyzeSaved(string symbol, string provider, HorizonDefinition horizon, DateTimeOffset now, string liveLimitation)
    {
        lock (gate)
        {
            var records = Read(Path).Where(entry => entry.Kind == "candle" && entry.Symbol == symbol && entry.Provider == provider &&
                entry.IntervalMinutes == horizon.CandleIntervalMinutes && entry.AvailableAt <= now && entry.CollectedAt <= now)
                .OrderBy(entry => entry.Timestamp).ToList();
            var groups = new List<List<HistoryEntry>>();
            foreach (var entry in records)
            {
                if (groups.Count == 0 || (!horizon.IsDaily && entry.Timestamp - groups[^1][^1].Timestamp != TimeSpan.FromMinutes(1)))
                    groups.Add([]);
                groups[^1].Add(entry);
            }
            foreach (var group in groups.AsEnumerable().Reverse())
            {
                if (group.Count < horizon.Periods + 1) continue;
                var last = group[^1];
                var asOf = group.Max(entry => entry.AvailableAt);
                var candles = group.Select(entry => new Candle(entry.Timestamp, entry.Open!.Value, entry.High!.Value,
                    entry.Low!.Value, entry.Close!.Value, entry.Volume)).ToList();
                var coverage = string.Join(" ", group.Select(entry => entry.CoverageWarning).OfType<string>().Distinct());
                var snapshot = new MarketSnapshot(symbol, provider, group.Max(entry => entry.CollectedAt), horizon.CandleIntervalMinutes,
                    new Quote(symbol, last.Close!.Value, asOf, provider), candles, DataWarning: coverage.Length == 0 ? null : coverage);
                var result = new StockAnalyzerEngine().Analyze(snapshot, horizon, asOf);
                if (result.Recommendation == Recommendation.Unavailable) continue;
                var notice = $"HISTORICAL analysis as of {asOf:O} from {group.Count} saved completed bars. Not live advice or an executable price. The projected {horizon.Label} range is a scenario from that date, not a current price target.";
                return result with
                {
                    HistoricalAsOf = asOf, SourceAgeMinutes = (long)(now - result.LastDataTimestamp!.Value).TotalMinutes,
                    Warnings = new[] { $"Live analysis unavailable: {liveLimitation}", notice }.Concat(result.Warnings).ToList(),
                    Reason = $"{notice} {result.Reason}", HistorySummary = Describe(symbol, provider),
                };
            }
            return null;
        }
    }

    private static List<HistoryEntry> Read(string path)
    {
        if (!File.Exists(path)) return [];
        return File.ReadLines(path).Select(line =>
        {
            var entry = JsonSerializer.Deserialize<HistoryEntry>(line, Options)
                ?? throw new InvalidDataException("Empty history record.");
            entry.Validate();
            return entry;
        }).ToList();
    }

    private static string? PublicUrl(string? url) =>
        Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.Scheme == "https" && uri.UserInfo.Length == 0
            ? uri.GetLeftPart(UriPartial.Path) : null;
}
