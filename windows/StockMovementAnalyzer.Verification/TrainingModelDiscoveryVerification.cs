using System.Text.Json;
using StockMovementAnalyzer.Windows;

internal static class TrainingModelDiscoveryVerification
{
    public static void Run(string root)
    {
        var models = Path.Combine(root, "models");
        var cached = Path.Combine(models, "models--Example--Chat-Model", "snapshots", "1234567890abcdef");
        var local = Path.Combine(models, "custom", "chat-model");
        CreateModel(cached);
        CreateModel(local);
        var incomplete = Path.Combine(models, "incomplete");
        CreateModel(incomplete);
        File.Delete(Path.Combine(incomplete, "model.safetensors"));
        var sharded = Path.Combine(models, "sharded");
        CreateModel(sharded);
        File.Delete(Path.Combine(sharded, "model.safetensors"));
        File.WriteAllText(Path.Combine(sharded, "model.safetensors.index.json"),
            """{"weight_map":{"layer.weight":"model-00001-of-00002.safetensors","other.weight":"model-00002-of-00002.safetensors"}}""");
        File.WriteAllText(Path.Combine(sharded, "model-00001-of-00002.safetensors"), "Test-only weight placeholder");
        var noChat = Path.Combine(models, "no-chat");
        CreateModel(noChat);
        File.Delete(Path.Combine(noChat, "tokenizer_config.json"));
        var vision = Path.Combine(models, "vision");
        CreateModel(vision);
        File.WriteAllText(Path.Combine(vision, "config.json"), """{"architectures":["CLIPModel"]}""");
        var corruptParent = Path.Combine(models, "corrupt-config");
        Directory.CreateDirectory(corruptParent);
        File.WriteAllText(Path.Combine(corruptParent, "config.json"), "not json");
        CreateModel(Path.Combine(corruptParent, "valid-child"));
        var result = TrainingModelDiscovery.Discover([models, models.ToUpperInvariant(), cached, Path.Combine(root, "missing")]);
        Require(result.Models.Count == 3, "Discovery must find complete nested/cached models once and exclude incomplete/non-chat/non-causal models.");
        Require(result.Models.Any(model => model.Name == "Example/Chat-Model (12345678)"),
            "Cached snapshot labels must identify model and revision, not just a hash.");
        Require(result.Models.Any(model => model.Name == "valid-child"), "An invalid parent config must not hide valid descendant models.");
        Require(result.Warnings.Count >= 5, "Incomplete and malformed model folders must be reported.");
        File.WriteAllText(Path.Combine(sharded, "model-00002-of-00002.safetensors"), "Test-only weight placeholder");
        Require(TrainingModelDiscovery.Discover([sharded]).Models.Count == 1, "Complete indexed shards must be discoverable.");
        Require(TrainingModelDiscovery.Discover([local]).Models.Single().Path == local,
            "Adding an exact model directory must work as well as a cache root.");
        using var cancellation = new CancellationTokenSource();
        cancellation.Cancel();
        var cancelled = false;
        try { TrainingModelDiscovery.Discover([models], cancellation.Token); }
        catch (OperationCanceledException) { cancelled = true; }
        Require(cancelled, "Discovery must respect application shutdown cancellation.");
        var schedule = new TrainingSchedule(ModelSearchRoots: [models]);
        var restored = JsonSerializer.Deserialize<TrainingSchedule>(JsonSerializer.Serialize(schedule));
        Require(restored?.ModelSearchRoots?.SequenceEqual([models]) == true, "Custom search roots must survive schedule persistence.");
    }

    private static void CreateModel(string directory)
    {
        Directory.CreateDirectory(directory);
        File.WriteAllText(Path.Combine(directory, "config.json"), """{"architectures":["Qwen2ForCausalLM"]}""");
        File.WriteAllText(Path.Combine(directory, "model.safetensors"), "Test-only weight placeholder");
        File.WriteAllText(Path.Combine(directory, "tokenizer.json"), "{}");
        File.WriteAllText(Path.Combine(directory, "tokenizer_config.json"), """{"chat_template":"test fixture chat template"}""");
    }

    private static void Require(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }
}
