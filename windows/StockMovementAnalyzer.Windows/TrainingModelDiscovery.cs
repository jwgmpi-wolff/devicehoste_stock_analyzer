using System.IO;
using System.Text.Json;

namespace StockMovementAnalyzer.Windows;

public sealed record TrainingModelOption(string Name, string Path)
{
    public string DisplayName => $"{Name} | {Path}";
}

public sealed record TrainingModelDiscoveryResult(
    IReadOnlyList<TrainingModelOption> Models, IReadOnlyList<string> Warnings);

public static class TrainingModelDiscovery
{
    public static IEnumerable<string> DefaultRoots(string trainingRoot)
    {
        var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        yield return Path.Combine(home, ".cache", "huggingface", "hub");
        yield return Path.Combine(home, "models");
        yield return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments), "models");
        yield return Path.Combine(trainingRoot, "models");
        yield return Path.Combine(Environment.CurrentDirectory, "training", "models");
        yield return Path.Combine(Environment.CurrentDirectory, "models");
        yield return Path.Combine(AppContext.BaseDirectory, "models");
        foreach (var variable in new[] { "HF_HUB_CACHE", "HUGGINGFACE_HUB_CACHE", "TRANSFORMERS_CACHE" })
            if (Environment.GetEnvironmentVariable(variable) is { Length: > 0 } cache) yield return cache;
        if (Environment.GetEnvironmentVariable("HF_HOME") is { Length: > 0 } hfHome)
            yield return Path.Combine(hfHome, "hub");
        if (Environment.GetEnvironmentVariable("XDG_CACHE_HOME") is { Length: > 0 } cacheHome)
            yield return Path.Combine(cacheHome, "huggingface", "hub");
    }

    public static TrainingModelDiscoveryResult Discover(IEnumerable<string> roots, CancellationToken cancellationToken = default)
    {
        var models = new List<TrainingModelOption>();
        var warnings = new List<string>();
        var visited = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var pending = new Stack<string>(roots.Where(root => !string.IsNullOrWhiteSpace(root)));
        while (pending.TryPop(out var candidate))
        {
            cancellationToken.ThrowIfCancellationRequested();
            try
            {
                var directory = Path.GetFullPath(Environment.ExpandEnvironmentVariables(candidate));
                if (!visited.Add(directory.TrimEnd(Path.DirectorySeparatorChar))) continue;
                var info = new DirectoryInfo(directory);
                FileAttributes attributes;
                try { attributes = File.GetAttributes(directory); }
                catch (Exception error) when (error is FileNotFoundException or DirectoryNotFoundException) { continue; }
                if ((attributes & FileAttributes.Directory) == 0)
                {
                    warnings.Add($"Search location is not a folder: {directory}");
                    continue;
                }
                if ((attributes & FileAttributes.ReparsePoint) != 0)
                {
                    warnings.Add($"Skipped linked folder to avoid recursion: {directory}");
                    continue;
                }
                if (File.Exists(Path.Combine(directory, "config.json")))
                {
                    try
                    {
                        var reason = UnavailableReason(directory);
                        if (reason is null) models.Add(new TrainingModelOption(ModelName(directory), directory));
                        else warnings.Add($"{directory}: {reason}");
                    }
                    catch (Exception error) when (error is IOException or UnauthorizedAccessException or JsonException)
                    {
                        warnings.Add($"Could not inspect model configuration in {directory}: {error.Message}");
                    }
                }
                foreach (var child in info.GetDirectories())
                {
                    if (child.Name is ".git" or "node_modules" or "blobs" or ".locks" ||
                        child.Name.StartsWith(".venv", StringComparison.OrdinalIgnoreCase)) continue;
                    pending.Push(child.FullName);
                }
            }
            catch (Exception error) when (error is IOException or UnauthorizedAccessException or JsonException or ArgumentException or NotSupportedException)
            {
                warnings.Add($"Could not inspect {candidate}: {error.Message}");
            }
        }
        return new TrainingModelDiscoveryResult(
            models.OrderBy(model => model.Name, StringComparer.OrdinalIgnoreCase).ThenBy(model => model.Path, StringComparer.OrdinalIgnoreCase).ToList(),
            warnings.OrderBy(warning => warning, StringComparer.OrdinalIgnoreCase).ToList());
    }

    public static string? UnavailableReason(string directory)
    {
        if (!Directory.Exists(directory)) return "Model folder does not exist.";
        if (!File.Exists(Path.Combine(directory, "config.json"))) return "No Hugging Face config.json was found.";
        using var config = JsonDocument.Parse(File.ReadAllText(Path.Combine(directory, "config.json")));
        if (config.RootElement.ValueKind != JsonValueKind.Object) return "Model config must be a JSON object.";
        if (config.RootElement.TryGetProperty("is_encoder_decoder", out var encoderDecoder) && encoderDecoder.ValueKind == JsonValueKind.True)
            return "Encoder/decoder models are not supported by this causal-language-model trainer.";
        if (config.RootElement.TryGetProperty("architectures", out var architectures) &&
            (architectures.ValueKind != JsonValueKind.Array || !architectures.EnumerateArray().Any(item =>
                item.ValueKind == JsonValueKind.String &&
                (item.GetString()!.EndsWith("ForCausalLM", StringComparison.Ordinal) || item.GetString()!.EndsWith("LMHeadModel", StringComparison.Ordinal)))))
            return "Model architecture is not a supported text causal-language-model candidate.";
        var weightIndex = Path.Combine(directory, "model.safetensors.index.json");
        if (File.Exists(weightIndex))
        {
            using var index = JsonDocument.Parse(File.ReadAllText(weightIndex));
            if (index.RootElement.ValueKind != JsonValueKind.Object ||
                !index.RootElement.TryGetProperty("weight_map", out var weights) ||
                weights.ValueKind != JsonValueKind.Object || !weights.EnumerateObject().Any())
                return "Safetensors shard index is invalid.";
            foreach (var shard in weights.EnumerateObject())
            {
                var name = shard.Value.ValueKind == JsonValueKind.String ? shard.Value.GetString() : null;
                if (string.IsNullOrWhiteSpace(name) || Path.GetFileName(name) != name ||
                    !name.EndsWith(".safetensors", StringComparison.OrdinalIgnoreCase) || !HasFile(directory, name))
                    return "Safetensors weights are incomplete; at least one indexed shard is missing.";
            }
        }
        else if (!HasFile(directory, "model.safetensors")) return "No complete safetensors base-model weights were found (Ollama/GGUF and adapters alone cannot be trained here).";
        if (!HasFile(directory, "tokenizer.json") && !HasFile(directory, "tokenizer.model") &&
            !(HasFile(directory, "vocab.json") && HasFile(directory, "merges.txt")))
            return "Tokenizer files are missing.";
        var template = HasFile(directory, "chat_template.jinja");
        var tokenizerConfig = Path.Combine(directory, "tokenizer_config.json");
        if (File.Exists(tokenizerConfig))
        {
            using var tokenizer = JsonDocument.Parse(File.ReadAllText(tokenizerConfig));
            if (tokenizer.RootElement.ValueKind == JsonValueKind.Object &&
                tokenizer.RootElement.TryGetProperty("chat_template", out var chat))
                template |= chat.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(chat.GetString()) ||
                            chat.ValueKind == JsonValueKind.Array && chat.GetArrayLength() > 0;
        }
        return template ? null : "A chat template is required for completion-only fine-tuning.";
    }

    private static bool HasFile(string directory, string name)
    {
        var file = new FileInfo(Path.Combine(directory, name));
        return file.Exists && file.Length > 0;
    }

    private static string ModelName(string directory)
    {
        var folder = new DirectoryInfo(directory);
        if (folder.Parent?.Name == "snapshots" && folder.Parent.Parent is { } repository &&
            repository.Name.StartsWith("models--", StringComparison.Ordinal))
            return $"{repository.Name["models--".Length..].Replace("--", "/")} ({folder.Name[..Math.Min(8, folder.Name.Length)]})";
        return folder.Name;
    }
}
