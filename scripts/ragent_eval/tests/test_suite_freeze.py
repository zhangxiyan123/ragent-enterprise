"""Offline suite sidecar integrity checks; fixtures have no model measurements."""
import json
import tempfile
import unittest
from pathlib import Path

from scripts.ragent_eval import runner


class SuiteFreezeTest(unittest.TestCase):
    def test_original_dataset_manifest_matches_all_scoring_inputs(self):
        _, hashes = runner.load_plan(runner.DEFAULT_SUITE)
        for field in ("suite_sha256", "inputs_sha256", "tool_schema_sha256",
                      "source_registry_sha256", "protocol_sha256", "manifest_sha256"):
            self.assertEqual(len(hashes[field]), 64)

    def test_modified_sidecar_rejected_by_original_manifest(self):
        with tempfile.TemporaryDirectory(prefix="ragent-suite-freeze-fixture-") as directory:
            parent = Path(directory)
            for name in ("suite.json", "inputs.jsonl", "tool-schema-snapshot.json",
                         "source-registry.json", "PROTOCOL.md", "manifest.json"):
                (parent / name).write_bytes(runner.DEFAULT_SUITE.with_name(name).read_bytes())
            schema = parent / "tool-schema-snapshot.json"
            data = json.loads(schema.read_text(encoding="utf-8-sig"))
            data["status"] = "intentionally-modified-test-fixture"
            schema.write_text(json.dumps(data), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "manifest hash.*tool-schema-snapshot"):
                runner.load_plan(parent / "suite.json")

    def test_sidecar_change_is_frozen_even_for_suite_without_manifest(self):
        with tempfile.TemporaryDirectory(prefix="ragent-suite-freeze-fixture-") as directory:
            parent = Path(directory)
            for name in ("suite.json", "inputs.jsonl", "tool-schema-snapshot.json",
                         "source-registry.json", "PROTOCOL.md"):
                (parent / name).write_bytes(runner.DEFAULT_SUITE.with_name(name).read_bytes())
            plan, before = runner.load_plan(parent / "suite.json")
            frozen_before = {**before, "plan": plan, "condition_id": "fixture"}
            store = runner.RunStore(parent / "run", frozen_before, False)
            store.close()
            schema = parent / "tool-schema-snapshot.json"
            schema.write_bytes(schema.read_bytes() + b"\n")
            _, after = runner.load_plan(parent / "suite.json")
            self.assertEqual(before["suite_sha256"], after["suite_sha256"])
            self.assertNotEqual(before["tool_schema_sha256"], after["tool_schema_sha256"])
            with self.assertRaisesRegex(ValueError, "metadata mismatch"):
                runner.RunStore(parent / "run", {**after, "plan": plan, "condition_id": "fixture"}, True)


if __name__ == "__main__":
    unittest.main()
