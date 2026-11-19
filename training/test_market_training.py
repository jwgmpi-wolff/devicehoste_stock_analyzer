import json
import os
from pathlib import Path
import tempfile
import unittest
from datetime import datetime, timedelta, timezone

from market_training import build_dataset, fine_tune, load_history


class DatasetTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.history = self.root / "history.jsonl"
        self.start = datetime(2025, 1, 1, tzinfo=timezone.utc)
        self.rows = []
        for index in range(200):
            time = self.start + timedelta(minutes=index)
            self.rows.append({
                "schemaVersion": 1, "kind": "candle", "symbol": "TEST", "provider": "Isolated test fixture",
                "timestamp": time.isoformat(), "availableAt": (time + timedelta(minutes=1)).isoformat(),
                "collectedAt": (self.start + timedelta(days=1)).isoformat(), "intervalMinutes": 1,
                "open": 100 + index * .01, "high": 101 + index * .01, "low": 99 + index * .01,
                "close": 100 + index * .01, "volume": 1000,
            })
        self.rows.append({
            "schemaVersion": 1, "kind": "event", "symbol": "TEST", "provider": "Isolated test fixture",
            "timestamp": (self.start + timedelta(minutes=15)).isoformat(),
            "availableAt": (self.start + timedelta(minutes=80)).isoformat(),
            "collectedAt": (self.start + timedelta(minutes=80)).isoformat(),
            "headline": "Synthetic test event", "source": "Fixture", "url": "https://example.com/event",
        })
        self.write_history()

    def write_history(self):
        self.history.write_text("".join(json.dumps(row) + "\n" for row in self.rows), encoding="utf-8")

    def build(self, name="dataset"):
        output = self.root / name
        manifest = build_dataset(self.history, output, interval=1, horizon=3)
        splits = {key: [json.loads(line) for line in (output / f"{key}.jsonl").read_text().splitlines()]
                  for key in ("train", "validation", "test")}
        return manifest, splits

    def test_chronological_purged_splits_and_observed_labels(self):
        manifest, splits = self.build()
        self.assertGreaterEqual(manifest["splitCounts"]["train"], 20)
        self.assertLess(max(row["metadata"]["labelEnd"] for row in splits["train"]), manifest["validationStart"])
        self.assertLess(max(row["metadata"]["labelEnd"] for row in splits["validation"]), manifest["testStart"])
        all_rows = sum(splits.values(), [])
        before, after = [], []
        for row in all_rows:
            evidence = json.loads(row["messages"][1]["content"])
            (before if evidence["asOf"] < self.rows[-1]["availableAt"] else after).append(evidence["events"])
            self.assertTrue(all(event["availableAt"] <= evidence["asOf"] for event in evidence["events"]))
            label = json.loads(row["messages"][2]["content"])
            self.assertEqual({"recommendation", "low", "high", "rationale"}, set(label))
            self.assertGreater(label["high"], label["low"])
            self.assertTrue(row["metadata"]["evidenceIds"])
        self.assertTrue(before and after)
        self.assertTrue(all(not events for events in before))
        self.assertTrue(all(events for events in after))
        self.assertEqual(1, manifest["eventRecords"])

    def test_deterministic_generation(self):
        first, _ = self.build()
        second, _ = self.build("again")
        self.assertEqual(first, second)
        for name in ("train", "validation", "test"):
            self.assertEqual((self.root / "dataset" / f"{name}.jsonl").read_bytes(),
                             (self.root / "again" / f"{name}.jsonl").read_bytes())

    def test_partial_coverage_survives_dataset_generation(self):
        warning = "Isolated fixture: incomplete daily records were excluded."
        for row in self.rows:
            row["coverageWarning"] = warning
        self.write_history()
        manifest, splits = self.build()
        self.assertEqual([warning], manifest["coverageWarnings"])
        self.assertTrue(all(row["metadata"]["coverageWarnings"] == [warning] for row in sum(splits.values(), [])))
        self.rows[0]["coverageWarning"] = ["not text"]
        self.write_history()
        with self.assertRaisesRegex(ValueError, "coverage warnings"):
            load_history(self.history)

    def test_duplicates_do_not_inflate_examples(self):
        before, _ = self.build()
        self.rows += self.rows[:50]
        self.write_history()
        after, _ = self.build("deduplicated")
        self.assertEqual(before["splitCounts"], after["splitCounts"])
        self.assertEqual(before["sourceRecords"], after["sourceRecords"])

    def test_daily_data_and_provider_isolation(self):
        self.rows = self.rows[:-1]
        for index, row in enumerate(self.rows):
            observed = self.start + timedelta(days=index)
            row.update(timestamp=observed.isoformat(), availableAt=(observed + timedelta(days=1)).isoformat(),
                       collectedAt=(self.start + timedelta(days=201)).isoformat(), intervalMinutes=1440)
        additional = [dict(row, provider="Second isolated test source", open=row["open"] * 2,
                           high=row["high"] * 2, low=row["low"] * 2, close=row["close"] * 2)
                      for row in self.rows]
        self.rows += additional
        self.write_history()
        destination = self.root / "daily"
        manifest = build_dataset(self.history, destination, interval=1440, horizon=5)
        self.assertEqual(0, manifest["eventRecords"])
        for line in (destination / "train.jsonl").read_text().splitlines():
            example = json.loads(line)
            evidence = json.loads(example["messages"][1]["content"])
            prices = [row["close"] for row in evidence["priceHistory"]]
            self.assertTrue(all(price < 200 for price in prices) or all(price >= 200 for price in prices))
            self.assertEqual(5, evidence["horizonBars"])
            self.assertEqual(1440, evidence["intervalMinutes"])

    def test_missing_intraday_bars_are_not_bridged(self):
        del self.rows[90:100]
        self.write_history()
        _, splits = self.build()
        for row in sum(splits.values(), []):
            evidence = json.loads(row["messages"][1]["content"])
            times = [datetime.fromisoformat(candle["timestamp"]) for candle in evidence["priceHistory"]]
            self.assertTrue(all(right - left == timedelta(minutes=1) for left, right in zip(times, times[1:])))
            as_of = datetime.fromisoformat(row["metadata"]["asOf"])
            end = datetime.fromisoformat(row["metadata"]["labelEnd"])
            self.assertEqual(timedelta(minutes=3), end - as_of)

    def test_invalid_or_insufficient_history_fails_explicitly(self):
        self.rows[0]["close"] = float("nan")
        self.write_history()
        with self.assertRaisesRegex(ValueError, "line 1"):
            self.build()
        self.rows = self.rows[1:12]
        self.write_history()
        with self.assertRaisesRegex(ValueError, "Insufficient"):
            self.build()
        self.assertFalse((self.root / "dataset").exists())

    def test_incomplete_candles_and_credential_urls_are_rejected(self):
        self.rows[0]["availableAt"] = self.rows[0]["timestamp"]
        self.write_history()
        with self.assertRaisesRegex(ValueError, "completed"):
            load_history(self.history)
        self.rows = self.rows[1:]
        self.rows[-1]["url"] = "https://example.com/event?token=not-a-real-secret"
        self.write_history()
        with self.assertRaisesRegex(ValueError, "public HTTPS"):
            load_history(self.history)

    @unittest.skipUnless(os.environ.get("TEST_LOCAL_TRAINING") == "1", "Opt-in actual LoRA CPU smoke test")
    def test_actual_offline_lora_training(self):
        import torch
        from tokenizers import Tokenizer
        from tokenizers.models import WordLevel
        from tokenizers.pre_tokenizers import WhitespaceSplit
        from transformers import GPT2Config, GPT2LMHeadModel, PreTrainedTokenizerFast

        torch.set_num_threads(1)
        model_path = self.root / "synthetic-base-model"
        tokenizer_backend = Tokenizer(WordLevel({"[UNK]": 0, "[EOS]": 1, "[PAD]": 2}, unk_token="[UNK]"))
        tokenizer_backend.pre_tokenizer = WhitespaceSplit()
        tokenizer = PreTrainedTokenizerFast(tokenizer_object=tokenizer_backend, unk_token="[UNK]",
                                           eos_token="[EOS]", pad_token="[PAD]")
        tokenizer.chat_template = (
            "{% for message in messages %}{{ message['role'] + ': ' + message['content'] + ' ' + eos_token + ' ' }}"
            "{% endfor %}{% if add_generation_prompt %}{{ 'assistant: ' }}{% endif %}"
        )
        tokenizer.save_pretrained(model_path)
        GPT2LMHeadModel(GPT2Config(vocab_size=3, n_layer=1, n_head=2, n_embd=16,
                                 n_positions=4096, eos_token_id=1, pad_token_id=2)).save_pretrained(model_path)
        self.build()
        adapter = self.root / "adapter"
        result = fine_tune(self.root / "dataset", model_path, adapter, epochs=.05)
        self.assertTrue((adapter / "adapter_model.safetensors").exists())
        self.assertTrue((adapter / "training-result.json").exists())
        self.assertIn("eval_loss", result["validation"])
        self.assertIn("test_loss", result["test"])
        with self.assertRaisesRegex(ValueError, "already exists"):
            fine_tune(self.root / "dataset", model_path, adapter)
        with (self.root / "dataset" / "train.jsonl").open("a") as output:
            output.write("{}\n")
        with self.assertRaisesRegex(ValueError, "integrity"):
            fine_tune(self.root / "dataset", model_path, self.root / "corrupted")


if __name__ == "__main__":
    unittest.main()
