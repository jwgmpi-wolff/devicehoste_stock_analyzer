using System.Diagnostics;
using System.Collections.ObjectModel;
using System.IO;
using System.Reflection;
using System.Text.Json;
using System.Windows;
using System.Windows.Threading;
using Microsoft.Win32;

namespace StockMovementAnalyzer.Windows;

public sealed record TrainingSchedule(
    bool Enabled = false, DateTimeOffset? NextRun = null, string Python = "py.exe", string BaseModel = "",
    int IntervalMinutes = 1440, int HorizonBars = 1, string LastOutcome = "No training runs yet.", int EveryHours = 24,
    string[]? ModelSearchRoots = null)
{
    public bool IsDue(DateTimeOffset now) => Enabled && NextRun is not null && NextRun <= now;
    public TrainingSchedule Complete(DateTimeOffset now, string outcome) =>
        this with { NextRun = Enabled ? now.AddHours(EveryHours) : null, LastOutcome = outcome };
}

public partial class MainWindow
{
    private static readonly string TrainingRoot = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "StockMovementAnalyzer", "training");
    private readonly MarketHistoryStore history = new(Path.Combine(TrainingRoot, "history.jsonl"));
    private readonly DispatcherTimer trainingTimer = new() { Interval = TimeSpan.FromMinutes(1) };
    private TrainingSchedule trainingSchedule = new();
    private CancellationTokenSource? trainingCancellation;
    private bool historyBusy;
    private string trainingPython = "py.exe";
    private string trainingBaseModel = "";
    private string trainingIntervalHours = "24";
    private string trainingStatus = "History is saved on refresh. Training is opt-in and local.";
    private string trainingModelStatus = "Discovering local training models...";
    private bool isDiscoveringTrainingModels;
    private TrainingModelOption? selectedTrainingModel;
    private readonly HashSet<string> modelSearchRoots = new(StringComparer.OrdinalIgnoreCase);

    public string TrainingPython { get => trainingPython; set => Set(ref trainingPython, value); }
    public string TrainingBaseModel { get => trainingBaseModel; set => Set(ref trainingBaseModel, value); }
    public ObservableCollection<TrainingModelOption> TrainingModelOptions { get; } = [];
    public TrainingModelOption? SelectedTrainingModel
    {
        get => selectedTrainingModel;
        set
        {
            Set(ref selectedTrainingModel, value);
            if (value is not null) TrainingBaseModel = value.Path;
        }
    }
    public bool CanDiscoverTrainingModels => !isDiscoveringTrainingModels;
    public string TrainingModelStatus { get => trainingModelStatus; set => Set(ref trainingModelStatus, value); }
    public string TrainingIntervalHours { get => trainingIntervalHours; set => Set(ref trainingIntervalHours, value); }
    public string TrainingStatus { get => trainingStatus; set => Set(ref trainingStatus, value); }
    public string AutoTrainerLabel => trainingSchedule.Enabled ? $"Auto trainer: ON ({trainingSchedule.EveryHours}h)" : "Auto trainer: OFF";

    private void InitializeTraining()
    {
        var path = Path.Combine(TrainingRoot, "schedule.json");
        try
        {
            if (File.Exists(path))
                trainingSchedule = JsonSerializer.Deserialize<TrainingSchedule>(File.ReadAllText(path))
                    ?? throw new InvalidDataException("Training schedule was empty.");
            if (trainingSchedule.EveryHours is < 1 or > 8760 || trainingSchedule.IntervalMinutes is not (1 or 1440) ||
                trainingSchedule.HorizonBars < 1 || (trainingSchedule.Enabled && trainingSchedule.NextRun is null))
                throw new InvalidDataException("Training schedule contains invalid values.");
            TrainingPython = trainingSchedule.Python;
            TrainingBaseModel = trainingSchedule.BaseModel;
            TrainingIntervalHours = trainingSchedule.EveryHours.ToString();
            foreach (var root in trainingSchedule.ModelSearchRoots ?? []) modelSearchRoots.Add(root);
            UpdateTrainingStatus(trainingSchedule.LastOutcome);
        }
        catch (Exception error) when (error is IOException or JsonException or InvalidDataException or UnauthorizedAccessException)
        {
            trainingSchedule = new();
            TrainingStatus = $"Training schedule could not load; auto trainer remains off: {error.Message}";
        }
        PropertyChanged?.Invoke(this, new(nameof(AutoTrainerLabel)));
        Loaded += async (_, _) => await DiscoverTrainingModelsAsync();
        trainingTimer.Tick += async (_, _) =>
        {
            if (trainingSchedule.IsDue(DateTimeOffset.UtcNow) && trainingCancellation is null)
                await RunTrainingAsync(true, scheduled: true);
        };
        trainingTimer.Start();
        Closing += (_, _) => { trainingTimer.Stop(); trainingCancellation?.Cancel(); };
    }

    private void SaveTrainingSchedule()
    {
        Directory.CreateDirectory(TrainingRoot);
        var path = Path.Combine(TrainingRoot, "schedule.json");
        File.WriteAllText(path + ".tmp", JsonSerializer.Serialize(trainingSchedule, new JsonSerializerOptions { WriteIndented = true }));
        File.Move(path + ".tmp", path, overwrite: true);
        PropertyChanged?.Invoke(this, new(nameof(AutoTrainerLabel)));
    }

    private void UpdateTrainingStatus(string message) => TrainingStatus = message +
        (trainingSchedule.Enabled ? $" Next run: {trainingSchedule.NextRun?.ToLocalTime():g}; app must remain open." : " Auto trainer is off.");

    private async void BrowseBaseModel_Click(object sender, RoutedEventArgs e)
    {
        await DiscoverTrainingModelsAsync();
        TrainingModelPicker.IsDropDownOpen = TrainingModelOptions.Count > 0;
    }

    private async void AddModelFolder_Click(object sender, RoutedEventArgs e)
    {
        if (!CanDiscoverTrainingModels) return;
        var dialog = new OpenFolderDialog { Title = "Add a base model folder or a folder containing local Hugging Face models" };
        if (dialog.ShowDialog(this) != true) return;
        modelSearchRoots.Add(dialog.FolderName);
        try
        {
            trainingSchedule = trainingSchedule with { ModelSearchRoots = modelSearchRoots.OrderBy(root => root).ToArray() };
            SaveTrainingSchedule();
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            TrainingModelStatus = $"Could not save this search location: {error.Message}";
            return;
        }
        await DiscoverTrainingModelsAsync(dialog.FolderName);
        TrainingModelPicker.IsDropDownOpen = TrainingModelOptions.Count > 0;
    }

    private async Task DiscoverTrainingModelsAsync(string? preferredRoot = null)
    {
        if (!CanDiscoverTrainingModels) return;
        Set(ref isDiscoveringTrainingModels, true, nameof(CanDiscoverTrainingModels));
        TrainingModelStatus = "Searching local Hugging Face caches and configured model folders (no downloads)...";
        var selectedPath = TrainingBaseModel;
        var roots = TrainingModelDiscovery.DefaultRoots(TrainingRoot).Concat(modelSearchRoots)
            .Concat(string.IsNullOrWhiteSpace(selectedPath) ? [] : new[] { selectedPath }).ToList();
        try
        {
            var found = await Task.Run(() => TrainingModelDiscovery.Discover(roots, lifetime.Token), lifetime.Token);
            selectedPath = TrainingBaseModel;
            TrainingModelOptions.Clear();
            foreach (var model in found.Models) TrainingModelOptions.Add(model);
            SelectedTrainingModel = found.Models.FirstOrDefault(model => string.Equals(model.Path, selectedPath, StringComparison.OrdinalIgnoreCase))
                ?? (preferredRoot is null ? null : found.Models.FirstOrDefault(model =>
                    string.Equals(model.Path, preferredRoot, StringComparison.OrdinalIgnoreCase) ||
                    model.Path.StartsWith(preferredRoot.TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase)));
            if (SelectedTrainingModel is null && string.IsNullOrWhiteSpace(selectedPath))
                SelectedTrainingModel = found.Models.FirstOrDefault();
            TrainingModelStatus = found.Models.Count == 0
                ? "No complete local trainable models found. Use Add model folder for other locations. Ollama/GGUF models are inference-only."
                : $"Found {found.Models.Count} local training model(s). Select a model from the dropdown; no download is performed.";
            if (!string.IsNullOrWhiteSpace(selectedPath) && SelectedTrainingModel is null)
                TrainingModelStatus += " The previously configured model is unavailable; choose an available model before training.";
            if (found.Warnings.Count > 0)
                TrainingModelStatus += $" {found.Warnings.Count} skipped/incomplete location(s): " +
                    string.Join(" ", found.Warnings);
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
        catch (Exception error)
        {
            TrainingModelStatus = $"Local model discovery failed: {error.Message}";
        }
        finally { Set(ref isDiscoveringTrainingModels, false, nameof(CanDiscoverTrainingModels)); }
    }

    private void AutoTrainer_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            if (trainingCancellation is not null) throw new InvalidOperationException("Wait for the current training job or cancel it first.");
            if (!trainingSchedule.Enabled)
            {
                ValidateTrainer();
                if (!int.TryParse(TrainingIntervalHours, out var hours) || hours is < 1 or > 8760)
                    throw new InvalidOperationException("Schedule interval must be 1-8760 hours.");
                if (MessageBox.Show(this,
                        $"Enable local LoRA training every {hours} hours using saved history and the current horizon? Runs only while this app is open. " +
                        "Training can use substantial CPU/GPU, memory, and disk. No model is downloaded or automatically activated.",
                        "Auto trainer", MessageBoxButton.YesNo, MessageBoxImage.Question) != MessageBoxResult.Yes) return;
            }
            var everyHours = trainingSchedule.Enabled ? trainingSchedule.EveryHours : int.Parse(TrainingIntervalHours);
            trainingSchedule = trainingSchedule with
            {
                Enabled = !trainingSchedule.Enabled, NextRun = !trainingSchedule.Enabled ? DateTimeOffset.UtcNow.AddHours(everyHours) : null,
                Python = TrainingPython.Trim(), BaseModel = TrainingBaseModel.Trim(),
                IntervalMinutes = SelectedHorizon.CandleIntervalMinutes, HorizonBars = SelectedHorizon.Periods,
                EveryHours = everyHours,
            };
            SaveTrainingSchedule();
            UpdateTrainingStatus($"Schedule saved ({trainingSchedule.HorizonBars} bars at {trainingSchedule.IntervalMinutes}m).");
        }
        catch (Exception error) { UpdateTrainingStatus($"Schedule change failed: {error.Message}"); }
    }

    private void ValidateTrainer()
    {
        if (string.IsNullOrWhiteSpace(TrainingPython)) throw new InvalidOperationException("Enter the training Python executable.");
        var reason = TrainingModelDiscovery.UnavailableReason(TrainingBaseModel.Trim());
        if (reason is not null) throw new InvalidOperationException($"Select a complete local base model: {reason}");
    }

    private async void BackfillHistory_Click(object sender, RoutedEventArgs e)
    {
        if (historyBusy) return;
        historyBusy = true;
        var symbols = Rows.Select(row => row.Symbol).ToList();
        if (symbols.Count == 0) { TrainingStatus = "Add watchlist symbols before backfill."; historyBusy = false; return; }
        var failures = new List<string>();
        var provider = MarketDataProvider;
        TrainingStatus = $"Backfilling {provider} daily prices and currently available news...";
        try
        {
            foreach (var symbol in symbols)
            {
                try
                {
                    var warning = await CreateAnalysisService(provider).BackfillAsync(symbol, lifetime.Token);
                    if (warning is not null) failures.Add($"{symbol}: {warning}");
                }
                catch (Exception error) { failures.Add($"{symbol}: {error.Message}"); }
            }
            UpdateTrainingStatus((failures.Count == 0 ? $"Backfill completed for {symbols.Count} symbols." : string.Join(" ", failures)) +
                " Refresh all to update technical advice and saved-history coverage.");
        }
        finally { historyBusy = false; }
    }

    private async void ImportHistory_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog { Title = "Import Android or external public history", Filter = "History JSONL (*.jsonl)|*.jsonl" };
        if (dialog.ShowDialog(this) != true) return;
        try
        {
            var count = await Task.Run(() => history.Import(dialog.FileName));
            UpdateTrainingStatus($"Imported {count} new records. Existing first-seen observations retained.");
        }
        catch (Exception error) { UpdateTrainingStatus($"History import failed: {error.Message}"); }
    }

    private void ExportHistory_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new SaveFileDialog { FileName = "market-history.jsonl", Filter = "History JSONL (*.jsonl)|*.jsonl" };
        if (dialog.ShowDialog(this) != true) return;
        try { history.Export(dialog.FileName); UpdateTrainingStatus("History exported."); }
        catch (Exception error) { UpdateTrainingStatus($"History export failed: {error.Message}"); }
    }

    private async void GenerateDataset_Click(object sender, RoutedEventArgs e) => await RunTrainingAsync(false);
    private async void FineTune_Click(object sender, RoutedEventArgs e) => await RunTrainingAsync(true);
    private void CancelTraining_Click(object sender, RoutedEventArgs e) => trainingCancellation?.Cancel();

    private async Task RunTrainingAsync(bool train, bool scheduled = false)
    {
        if (trainingCancellation is not null) { TrainingStatus = "A dataset/training job is already running."; return; }
        using var cancellation = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
        trainingCancellation = cancellation;
        string? run = null;
        try
        {
            var python = scheduled ? trainingSchedule.Python : TrainingPython.Trim();
            var baseModel = scheduled ? trainingSchedule.BaseModel : TrainingBaseModel.Trim();
            if (train && TrainingModelDiscovery.UnavailableReason(baseModel) is { } reason)
                throw new InvalidOperationException($"Choose a complete local Hugging Face base model: {reason}");
            var interval = scheduled ? trainingSchedule.IntervalMinutes : SelectedHorizon.CandleIntervalMinutes;
            var horizon = scheduled ? trainingSchedule.HorizonBars : SelectedHorizon.Periods;
            if (!scheduled && !trainingSchedule.Enabled)
                trainingSchedule = trainingSchedule with { Python = python, BaseModel = baseModel };
            if (scheduled)
            {
                trainingSchedule = trainingSchedule.Complete(DateTimeOffset.UtcNow, "Scheduled job started; see run logs if interrupted.");
                SaveTrainingSchedule();
            }
            run = Path.Combine(TrainingRoot, "runs", $"{DateTime.UtcNow:yyyyMMdd-HHmmss}-{Guid.NewGuid():N}");
            Directory.CreateDirectory(run);
            var snapshot = Path.Combine(run, "history.jsonl");
            await Task.Run(() => history.Export(snapshot), cancellation.Token);
            var script = Path.Combine(run, "market_training.py");
            using (var resource = Assembly.GetExecutingAssembly().GetManifestResourceStream("market_training.py")
                ?? throw new InvalidOperationException("Bundled trainer was not found."))
            using (var target = File.Create(script)) await resource.CopyToAsync(target, cancellation.Token);
            var dataset = Path.Combine(run, "dataset");
            TrainingStatus = $"Generating chronological datasets. Logs: {run}";
            await RunPythonAsync(python, script, run, "dataset", cancellation.Token,
                "build", "--history", snapshot, "--output", dataset, "--interval", interval.ToString(), "--horizon", horizon.ToString());
            if (train)
            {
                TrainingStatus = $"Fine-tuning locally; refresh remains available. Logs: {run}";
                await RunPythonAsync(python, script, run, "training", cancellation.Token,
                    "train", "--dataset", dataset, "--base-model", baseModel, "--output", Path.Combine(run, "adapter"));
                if (!File.Exists(Path.Combine(run, "adapter", "training-result.json")))
                    throw new InvalidOperationException("Trainer exited without a completed training result.");
            }
            var outcome = $"{(train ? "Fine-tuning completed (adapter not activated)" : "Datasets generated")}: {run}";
            trainingSchedule = train ? trainingSchedule.Complete(DateTimeOffset.UtcNow, outcome) : trainingSchedule with { LastOutcome = outcome };
            SaveTrainingSchedule();
            UpdateTrainingStatus(outcome);
        }
        catch (Exception error)
        {
            var outcome = $"{(error is OperationCanceledException ? "Job cancelled" : $"Job failed: {error.Message}")}. " +
                          (run is null ? "" : $"Logs and incomplete output retained: {run}");
            trainingSchedule = train ? trainingSchedule.Complete(DateTimeOffset.UtcNow, outcome) : trainingSchedule with { LastOutcome = outcome };
            try { SaveTrainingSchedule(); }
            catch (Exception saveError) when (saveError is IOException or UnauthorizedAccessException)
            { outcome += $" Schedule persistence failed: {saveError.Message}"; }
            UpdateTrainingStatus(outcome);
        }
        finally { trainingCancellation = null; }
    }

    private static async Task RunPythonAsync(string python, string script, string run, string logName,
        CancellationToken cancellationToken, params string[] arguments)
    {
        var start = new ProcessStartInfo(python) { UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardOutput = true, RedirectStandardError = true, WorkingDirectory = run };
        start.ArgumentList.Add(script);
        foreach (var argument in arguments) start.ArgumentList.Add(argument);
        start.Environment["HF_HUB_OFFLINE"] = "1";
        start.Environment["TRANSFORMERS_OFFLINE"] = "1";
        start.Environment["PYTHONUNBUFFERED"] = "1";
        using var process = Process.Start(start) ?? throw new InvalidOperationException("Python could not start.");
        using var stdout = File.CreateText(Path.Combine(run, $"{logName}.stdout.log"));
        using var stderr = File.CreateText(Path.Combine(run, $"{logName}.stderr.log"));
        var output = process.StandardOutput.BaseStream.CopyToAsync(stdout.BaseStream);
        var errors = process.StandardError.BaseStream.CopyToAsync(stderr.BaseStream);
        try { await process.WaitForExitAsync(cancellationToken); }
        catch (OperationCanceledException)
        {
            if (!process.HasExited) process.Kill(entireProcessTree: true);
            await process.WaitForExitAsync();
            throw;
        }
        finally { await Task.WhenAll(output, errors); }
        if (process.ExitCode != 0)
            throw new InvalidOperationException($"Python exited {process.ExitCode}; see {logName}.stderr.log for prerequisites or data errors");
    }
}
