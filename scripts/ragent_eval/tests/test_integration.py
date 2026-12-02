"""Cross-component fixtures; never interpret these answers as Ragent results."""
from __future__ import annotations

import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path

from scripts.ragent_eval import runner, scoring
from scripts.ragent_eval.tests.test_runner import FixtureServer


class RunnerScorerIntegrationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="ragent-eval-integration-fixture-")
        self.output = Path(self.temp.name)
        self.server = FixtureServer()
        self.suite = json.loads(runner.DEFAULT_SUITE.read_text(encoding="utf-8-sig"))
        self.schemas = json.loads(
            runner.DEFAULT_SUITE.with_name("tool-schema-snapshot.json").read_text(encoding="utf-8-sig")
        )["tools"]

    def tearDown(self):
        self.server.close()
        self.temp.cleanup()

    def execute(self, case_ids):
        plan, hashes = runner.load_plan(runner.DEFAULT_SUITE, cases=case_ids)
        frozen = {
            **hashes, "condition_id": "integration-fixture-only",
            "base_url": self.server.url, "endpoint": "/rag/eval/chat",
            "deep_thinking": False, "timeout_seconds": 0.12, "plan": plan,
            "runtime_declaration": {"fixture": True}, "condition_declaration": {},
            "runtime_verified": False,
        }
        store = runner.RunStore(self.output, frozen, False)
        try:
            with contextlib.redirect_stdout(io.StringIO()):
                runner.execute_plan(store, {})
            rows, meta = list(store.rows), dict(store.meta)
        finally:
            store.close()
        scores, summary = scoring.score_dataset(
            self.suite, hashes["suite_sha256"], rows, meta=meta, schemas=self.schemas
        )
        return rows, scores, summary

    def test_pilot_capture_is_consumed_without_sending_gold_or_inventing_passes(self):
        rows, scores, summary = self.execute(
            ["RAG-E02", "RAG-B02", "TOOL01", "ROUTE06", "MULTI02"]
        )
        self.assertEqual(len(rows), 7)
        self.assertEqual(summary["turns"]["planned"], 7)
        self.assertEqual(summary["turns"]["executed"], 7)
        self.assertEqual(summary["scenarios"]["planned"], 5)
        self.assertEqual(summary["turns"]["passed"], 0)
        self.assertTrue(all(score["semantic"]["status"] == "UNKNOWN" for score in scores))
        self.assertTrue(all(not score.get("capture_errors") for score in scores))
        self.assertFalse(summary["runtime_verified"])
        self.assertEqual(summary["turns"]["dimensions"]["context_faithfulness"]["unknown"], 7)
        self.assertIsNone(summary["turns"]["required_fact_coverage"]["macro_mean_scored"])
        self.assertTrue(all(set(query) <= {"question", "conversationId", "deepThinking"}
                            for query in self.server.calls))
        report = scoring.render_report(scores, summary)
        self.assertIn("Unknown", report)
        self.assertIn("fixture", report)

    def test_failed_multiturn_retains_unsubmitted_turn_in_planned_denominator(self):
        scenario = next(s for s in self.suite["scenarios"] if s["case_id"] == "MULTI02")
        self.server.modes[scenario["turns"][1]["question"]] = "timeout"
        rows, scores, summary = self.execute(["MULTI02"])
        self.assertEqual([row["status"] for row in rows], ["SUCCESS", "TIMEOUT", "PENDING"])
        self.assertEqual(len(self.server.calls), 2)
        self.assertEqual(summary["turns"]["planned"], 3)
        self.assertEqual(summary["turns"]["executed"], 2)
        self.assertEqual(summary["turns"]["passed"], 0)
        self.assertFalse(scores[2]["executed"])
        self.assertEqual(scores[2]["overall"]["status"], "UNKNOWN")
        self.assertEqual(summary["scenarios"]["planned"], 1)
        self.assertEqual(summary["scenarios"]["failed"], 1)

    def test_completed_answer_without_saved_message_does_not_continue_multiturn(self):
        scenario = next(s for s in self.suite["scenarios"] if s["case_id"] == "MULTI02")
        self.server.modes[scenario["turns"][0]["question"]] = "empty-finish"
        rows, scores, summary = self.execute(["MULTI02"])
        self.assertEqual([row["status"] for row in rows], ["SUCCESS", "PENDING", "PENDING"])
        self.assertFalse(rows[0]["continuation_safe"])
        self.assertEqual(rows[0]["completion_payload"], {})
        self.assertEqual(len(self.server.calls), 1)
        self.assertEqual(summary["turns"]["executed"], 1)
        self.assertEqual(summary["turns"]["planned"], 3)
        self.assertEqual(summary["scenarios"]["passed"], 0)


if __name__ == "__main__":
    unittest.main()
