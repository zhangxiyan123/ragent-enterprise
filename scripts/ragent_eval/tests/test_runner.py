"""Local protocol fixtures only; these tests do not measure Ragent quality."""
from __future__ import annotations

import contextlib
import io
import json
import tempfile
import threading
import time
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from scripts.ragent_eval import runner


def fixture_snapshot(question, conversation="fixture-conversation", task="fixture-task"):
    return {"schemaVersion": runner.SCHEMA, "captureId": "fixture-capture",
            "conversationId": conversation, "taskId": task, "traceId": "fixture-trace",
            "originalQuestion": question, "rewrittenQuestion": question,
            "subquestions": [question], "responseMode": "RAG",
            "guidance": {"clarificationRequired": False, "prompt": None},
            "historyMetadata": {"messageCount": 0, "summaryPresent": False, "summaryMessageCount": 0},
            "routes": [], "selectedContexts": [], "kbContext": "", "mcpContext": "",
            "toolCalls": [], "promptMessages": [{"role": "user", "content": question}],
            "captureComplete": True, "captureErrors": []}


def sse(kind, payload):
    data = payload if isinstance(payload, str) else json.dumps(payload, ensure_ascii=False)
    return ("event: " + kind + "\r\ndata: " + data + "\r\n\r\n").encode()


class FixtureServer:
    def __init__(self):
        self.calls = []
        self.login_calls = []
        self.modes = {}
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                outer.login_calls.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({"code": "0", "data": {"token": "fixture-token"}}).encode())

            def do_GET(self):
                query = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
                outer.calls.append(query)
                question = query["question"][0]
                mode = outer.modes.get(question, "ok")
                conversation = query.get("conversationId", ["fixture-conversation-" + str(len(outer.calls))])[0]
                task = "fixture-task-" + str(len(outer.calls))
                capture = fixture_snapshot(question, conversation, task)
                if mode == "wrong-question":
                    capture["originalQuestion"] = "wrong"
                if mode == "wrong-meta":
                    capture["taskId"] = "wrong-task"
                if mode == "incomplete-capture":
                    capture["captureComplete"] = False
                if mode == "capture-errors":
                    capture["captureErrors"] = ["fixture error"]
                if mode == "trace-disabled":
                    capture["traceId"] = None
                body = sse("meta", {"conversationId": conversation, "taskId": task})
                if mode != "missing-snapshot":
                    body += sse("evaluation", capture)
                body += sse("message", {"type": "think", "delta": "thinking fixture"})
                body += sse("message", {"type": "response", "delta": ""})
                body += sse("message", {"type": "response", "delta": "中文回答"})
                finish = sse("finish", {"messageId": "fixture-message", "title": "fixture-title"})
                done = sse("done", "[DONE]")
                endings = {
                    "missing-terminal": b"", "timeout": b"",
                    "error": sse("error", {"message": "fixture-error"}),
                    "reject": sse("reject", {"message": "fixture-reject"}),
                    "cancel": sse("cancel", {"messageId": "fixture-message"}) + done,
                    "done-alone": done,
                    "complete-only": sse("complete", {"messageId": "fixture-message"}),
                    "complete-before-valid-end": sse("complete", {}) + finish + done,
                    "finish-alone": finish,
                    "done-before-finish": done + finish,
                    "duplicate-finish": finish + finish + done,
                    "duplicate-done": finish + done + done,
                    "bad-done": finish + sse("done", "wrong"),
                    "bad-finish": sse("finish", {"messageId": 123}) + done,
                    "non-json-finish": sse("finish", "not-json") + done,
                    "empty-finish": sse("finish", {}) + done,
                    "message-after-finish": finish + sse("message", {"type": "response", "delta": "尾部"}) + done,
                    "message-after-done": finish + done + sse("message", {"type": "response", "delta": "尾部"}),
                    "error-after-finish": finish + sse("error", {"message": "fixture-error"}) + done,
                    "cancel-after-finish": finish + sse("cancel", {}) + done,
                    "truncated-done": finish + b"event: done\r\ndata: [DONE]\r\n",
                }
                body += endings.get(mode, finish + done)
                if mode == "unfinished-frame":
                    body += b"event: message\ndata: {\"type\":\"response\"}"
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                if mode == "late-broken-eof":
                    self.send_header("Content-Length", str(len(body) + 20))
                self.end_headers()
                try:
                    # Split across UTF-8 boundaries and field/CRLF boundaries.
                    for i in range(0, len(body), 7):
                        self.wfile.write(body[i:i + 7])
                        self.wfile.flush()
                    if mode == "timeout":
                        time.sleep(0.25)
                except (BrokenPipeError, ConnectionResetError):
                    pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.url = f"http://127.0.0.1:{self.server.server_port}"

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)


class RunnerTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="ragent-runner-test-")
        self.directory = Path(self.temp.name)

    def tearDown(self):
        self.temp.cleanup()

    def frozen(self, plan, url="http://127.0.0.1:1"):
        return {"suite_sha256": "fixture-suite-sha256", "inputs_sha256": "fixture-input-sha256",
                "condition_id": "fixture-condition", "base_url": url, "endpoint": "/rag/eval/chat",
                "deep_thinking": False, "timeout_seconds": 0.08, "plan": plan,
                "runtime_declaration": {"fixture": True}, "condition_declaration": {},
                "runtime_verified": False}

    def plan(self, multi=True):
        return [{"case_id": "fixture-multi", "module": "multiturn", "turns": [
            {"turn_id": i, "question": f"fixture-question-{i}"} for i in range(1, 4 if multi else 2)]},
            {"case_id": "fixture-single", "module": "rag_enterprise", "turns": [
                {"turn_id": 1, "question": "fixture-next-scenario"}]}]

    def success(self, base, headers, question, conversation, timeout, deep):
        return {"answer": "test fixture answer", "status": "SUCCESS", "ttft_ms": 1,
                "total_latency_ms": 2, "conversation_id": conversation or "fixture-new-" + question,
                "task_id": "fixture-task", "trace_id": "fixture-trace", "evaluation": {},
                "protocol_errors": [], "sse_events": []}

    def run_store(self, store, **kwargs):
        with contextlib.redirect_stdout(io.StringIO()):
            return runner.execute_plan(store, {}, **kwargs)

    def test_real_suite_48_83_dry_run_is_offline_and_has_no_gold(self):
        output = io.StringIO()
        with patch.object(runner, "authenticate", side_effect=AssertionError("must be offline")), \
             patch.object(runner.urllib.request, "build_opener", side_effect=AssertionError("no network")), \
             contextlib.redirect_stdout(output):
            self.assertEqual(runner.main(["--condition-id", "fixture", "--dry-run"]), 0)
        payload = json.loads(output.getvalue())
        self.assertEqual((payload["scenarios"], payload["turns"]), (48, 83))
        self.assertEqual(payload["network_calls"], 0)
        for scenario in payload["plan"]:
            self.assertEqual(set(scenario), {"case_id", "module", "turns"})
            for turn in scenario["turns"]:
                self.assertEqual(set(turn), {"turn_id", "question"})

    def test_multiline_sse_segmented_chinese(self):
        events = []
        parser = runner.SSEParser(events.append)
        raw = (Path(__file__).parent / "fixtures/multiline.sse").read_bytes()
        for byte in raw:
            parser.feed(bytes([byte]))
        parser.feed(b"", final=True)
        self.assertEqual(events[0]["data"], {"type": "response", "delta": "中文测试"})
        self.assertIn("\n", events[0]["raw_data"])
        self.assertFalse(parser.unfinished)

    def test_five_representatives_seven_turns_real_suite_http_fixture(self):
        plan, hashes = runner.load_plan(runner.DEFAULT_SUITE,
            cases=["RAG-E02", "RAG-B02", "TOOL01", "ROUTE06", "MULTI02"])
        self.assertEqual((len(plan), sum(len(s["turns"]) for s in plan)), (5, 7))
        server = FixtureServer()
        store = runner.RunStore(self.directory, {**self.frozen(plan, server.url), **hashes}, False)
        try:
            summary = self.run_store(store)
            self.assertEqual(summary["latest_status_counts"], {"SUCCESS": 7})
            self.assertEqual(len(server.calls), 7)
            self.assertTrue(all(set(q) <= {"question", "deepThinking", "conversationId"} for q in server.calls))
            multi = [r for r in store.rows if r["case_id"] == "MULTI02"]
            self.assertEqual(len({r["conversation_id"] for r in multi}), 1)
            self.assertEqual(len({r["conversation_id"] for r in store.rows}), 5)
            self.assertIsNotNone(store.rows[0]["ttft_ms"])
            response_time = next(e["received_ms"] for e in store.rows[0]["sse_events"]
                if e["event"] == "message" and e["data"].get("type") == "response" and e["data"].get("delta"))
            self.assertEqual(store.rows[0]["ttft_ms"], response_time)
        finally:
            store.close()
            server.close()

    def test_success_resume_no_second_calls(self):
        frozen = self.frozen(self.plan())
        store = runner.RunStore(self.directory, frozen, False)
        self.run_store(store, transport=self.success)
        store.close()
        resumed = runner.RunStore(self.directory, frozen, True)
        try:
            with patch.object(runner, "call_chat", side_effect=AssertionError("must not retry")):
                summary = self.run_store(resumed, transport=lambda *a: self.fail("called twice"))
            self.assertEqual(summary["latest_status_counts"], {"SUCCESS": 4})
            self.assertEqual(len(resumed.rows), 4)
        finally:
            resumed.close()

    def test_confirmed_success_prefix_can_resume_remaining_turns(self):
        frozen = self.frozen(self.plan())
        store = runner.RunStore(self.directory, frozen, False)
        scenario = frozen["plan"][0]
        turn = scenario["turns"][0]
        common = store.common(scenario, turn, 1)
        store.journal(common, "STARTED")
        first = {**common, **self.success(frozen["base_url"], {}, turn["question"], None, 1, False)}
        store.record(first)
        # A crash after a complete result but before FINISHED is safe to resume.
        store.close()
        resumed = runner.RunStore(self.directory, frozen, True)
        calls = []
        try:
            summary = self.run_store(resumed, transport=lambda *a: (calls.append(a) or self.success(*a)))
            self.assertEqual(len(calls), 3)
            self.assertEqual(calls[0][2], "fixture-question-2")
            self.assertEqual(calls[0][3], first["conversation_id"])
            self.assertIsNone(calls[-1][3])
            self.assertEqual(summary["latest_status_counts"], {"SUCCESS": 4})
        finally:
            resumed.close()

    def test_single_failure_retry_is_explicit_new_attempt(self):
        frozen = self.frozen(self.plan(multi=False))
        store = runner.RunStore(self.directory, frozen, False)
        def failure(*args):
            row = self.success(*args)
            row["status"] = "ERROR" if args[2] == "fixture-question-1" else "SUCCESS"
            return row
        self.run_store(store, transport=failure)
        store.close()
        resumed = runner.RunStore(self.directory, frozen, True)
        self.run_store(resumed, transport=lambda *a: self.fail("implicit single retry"))
        resumed.close()
        restarted = runner.RunStore(self.directory, frozen, True)
        calls = []
        try:
            summary = self.run_store(restarted, restart_failed=True,
                transport=lambda *a: (calls.append(a) or self.success(*a)))
            self.assertEqual(len(calls), 1)
            self.assertIsNone(calls[0][3])
            self.assertEqual(summary["latest_status_counts"], {"SUCCESS": 2})
            self.assertEqual(len(restarted.rows), 3)
            self.assertEqual(restarted.rows[-1]["attempt_number"], 2)
        finally:
            restarted.close()

    def test_metadata_mismatch_prevents_resume(self):
        frozen = self.frozen(self.plan())
        runner.RunStore(self.directory, frozen, False).close()
        with self.assertRaisesRegex(ValueError, "metadata mismatch"):
            runner.RunStore(self.directory, {**frozen, "condition_id": "other"}, True)

    def test_multi_failure_pending_denominator_and_new_conversation_restart(self):
        plan = self.plan()
        frozen = self.frozen(plan)
        calls = []
        def fail_second(*args):
            calls.append(args)
            result = self.success(*args)
            if args[2] == "fixture-question-2":
                result["status"] = "TIMEOUT"
            return result
        store = runner.RunStore(self.directory, frozen, False)
        summary = self.run_store(store, transport=fail_second)
        store.close()
        self.assertEqual(len(calls), 3)
        self.assertEqual(summary["latest_status_counts"], {"SUCCESS": 2, "TIMEOUT": 1, "PENDING": 1})
        resumed = runner.RunStore(self.directory, frozen, True)
        self.run_store(resumed, transport=lambda *a: self.fail("unsafe retry"))
        resumed.close()
        retried = runner.RunStore(self.directory, frozen, True)
        retry_calls = []
        def retry(*args):
            retry_calls.append(args)
            return self.success(*args)
        try:
            summary = self.run_store(retried, restart_failed=True, transport=retry)
            self.assertEqual(len(retry_calls), 3)
            self.assertIsNone(retry_calls[0][3])
            self.assertEqual(summary["latest_status_counts"], {"SUCCESS": 4})
            self.assertEqual(len(retried.rows), 7)
            self.assertEqual([r["attempt_number"] for r in retried.rows[-3:]], [2, 2, 2])
        finally:
            retried.close()

    def test_interrupted_dispatch_is_never_blindly_retried(self):
        frozen = self.frozen(self.plan())
        store = runner.RunStore(self.directory, frozen, False)
        first = frozen["plan"][0]
        store.journal(store.common(first, first["turns"][0], 1), "STARTED")
        store.close()
        resumed = runner.RunStore(self.directory, frozen, True)
        calls = []
        try:
            summary = self.run_store(resumed, transport=lambda *a: (calls.append(a) or self.success(*a)))
            self.assertEqual(len(calls), 1)
            self.assertEqual(summary["latest_status_counts"], {"PENDING": 3, "SUCCESS": 1})
            self.assertIn("interrupted_request_completion_unknown", resumed.rows[0]["protocol_errors"])
        finally:
            resumed.close()

    def test_partial_tail_requires_explicit_recovery_and_preserves_bytes(self):
        path = self.directory / "results.jsonl"
        raw = b'{"complete":true}\n{"broken":'
        path.write_bytes(raw)
        with self.assertRaisesRegex(ValueError, "damaged row"):
            runner.read_journal(path)
        self.assertEqual(path.read_bytes(), raw)
        self.assertEqual(runner.read_journal(path, True), [{"complete": True}])
        archives = list(self.directory.glob("results.jsonl.damaged-*"))
        self.assertEqual(len(archives), 1)
        self.assertEqual(archives[0].read_bytes(), raw)
        self.assertTrue((self.directory / "recovery.jsonl").exists())

    def test_empty_output_is_not_silently_a_new_resumed_run(self):
        (self.directory / "results.jsonl").touch()
        with self.assertRaisesRegex(ValueError, "requires run-meta"):
            runner.RunStore(self.directory, self.frozen(self.plan()), True)

    def test_current_lock_cannot_be_recovered(self):
        frozen = self.frozen(self.plan())
        store = runner.RunStore(self.directory, frozen, False)
        try:
            with self.assertRaisesRegex(ValueError, "runner.lock exists"):
                runner.RunStore(self.directory, frozen, True, True)
        finally:
            store.close()

    def test_live_lock_blocks_recovery_before_journal_mutation(self):
        frozen = self.frozen(self.plan())
        store = runner.RunStore(self.directory, frozen, False)
        raw = b'{"partial":'
        store.result_path.write_bytes(raw)
        try:
            with self.assertRaisesRegex(ValueError, "runner.lock exists"):
                runner.RunStore(self.directory, frozen, True, True)
            self.assertEqual(store.result_path.read_bytes(), raw)
            self.assertFalse(list(self.directory.glob("results.jsonl.damaged-*")))
        finally:
            store.close()

    def test_journal_validation_failure_releases_only_owned_lock(self):
        frozen = self.frozen(self.plan())
        store = runner.RunStore(self.directory, frozen, False)
        store.result_path.write_bytes(b'{"partial":')
        store.close()
        with self.assertRaisesRegex(ValueError, "damaged row"):
            runner.RunStore(self.directory, frozen, True)
        self.assertFalse((self.directory / "runner.lock").exists())

    def test_trace_disabled_snapshot_is_valid(self):
        server = FixtureServer()
        server.modes["trace-disabled"] = "trace-disabled"
        try:
            result = runner.call_chat(server.url, {}, "trace-disabled", timeout=1)
            self.assertEqual(result["status"], "SUCCESS")
            self.assertIsNone(result["trace_id"])
            self.assertEqual(result["protocol_errors"], [])
        finally:
            server.close()

    def test_real_chat_success_sequence_and_nullable_completion_payload(self):
        server = FixtureServer()
        try:
            for mode in ("ok", "empty-finish"):
                with self.subTest(mode=mode):
                    server.modes[mode] = mode
                    result = runner.call_chat(server.url, {}, mode, timeout=1)
                    self.assertEqual(result["status"], "SUCCESS")
                    self.assertEqual(result["protocol_errors"], [])
                    self.assertEqual([event["event"] for event in result["sse_events"]],
                                     ["meta", "evaluation", "message", "message", "message", "finish", "done"])
                    self.assertEqual(result["sse_events"][-1]["raw_data"], "[DONE]")
                    self.assertEqual(result["task_id"], result["evaluation"]["taskId"])
                    self.assertEqual(result["conversation_id"], result["evaluation"]["conversationId"])
        finally:
            server.close()

    def test_success_requires_ordered_finish_done_and_preserves_partial_capture(self):
        server = FixtureServer()
        try:
            modes = {
                "done-alone": "done_without_finish",
                "complete-only": "unsupported_complete_event",
                "complete-before-valid-end": "unsupported_complete_event",
                "finish-alone": "missing_done_event",
                "done-before-finish": "finish_out_of_order_or_duplicate",
                "duplicate-finish": "finish_out_of_order_or_duplicate",
                "duplicate-done": "duplicate_done",
                "bad-done": "invalid_done_payload",
                "bad-finish": "invalid_finish_payload",
                "non-json-finish": "invalid_finish_payload",
                "message-after-finish": "message_after_terminal",
                "message-after-done": "message_after_terminal",
                "truncated-done": "unterminated_sse_frame",
            }
            for mode, error in modes.items():
                with self.subTest(mode=mode):
                    server.modes[mode] = mode
                    result = runner.call_chat(server.url, {}, mode, timeout=1)
                    self.assertEqual(result["status"], "PROTOCOL_ERROR")
                    self.assertIn(error, result["protocol_errors"])
                    self.assertTrue(result["answer"].startswith("中文回答"))
                    self.assertIsNotNone(result["evaluation"])
                    self.assertIsNotNone(result["ttft_ms"])
        finally:
            server.close()

    def test_cancel_and_error_never_become_success_after_done(self):
        server = FixtureServer()
        try:
            for mode, expected in (("cancel", "CANCELLED"), ("cancel-after-finish", "CANCELLED"),
                                   ("error-after-finish", "ERROR")):
                with self.subTest(mode=mode):
                    server.modes[mode] = mode
                    result = runner.call_chat(server.url, {}, mode, timeout=1)
                    self.assertEqual(result["status"], expected)
                    self.assertEqual(result["answer"], "中文回答")
                    self.assertEqual(result["sse_events"][-1]["event"], "done")
        finally:
            server.close()

    def test_cancelled_run_can_resume_without_redispatch(self):
        frozen = self.frozen(self.plan(multi=False))
        store = runner.RunStore(self.directory, frozen, False)
        try:
            def cancel(*args):
                return {**self.success(*args), "status": "CANCELLED"}
            self.run_store(store, transport=cancel)
        finally:
            store.close()
        resumed = runner.RunStore(self.directory, frozen, True)
        try:
            summary = self.run_store(resumed, transport=lambda *args: self.fail("cancelled request retried"))
            self.assertEqual(summary["latest_status_counts"], {"CANCELLED": 2})
        finally:
            resumed.close()

    def test_transport_protocol_failures_and_late_broken_eof(self):
        server = FixtureServer()
        try:
            for mode, expected in [("wrong-question", "PROTOCOL_ERROR"), ("wrong-meta", "PROTOCOL_ERROR"),
                                   ("incomplete-capture", "PROTOCOL_ERROR"), ("capture-errors", "PROTOCOL_ERROR"),
                                   ("missing-snapshot", "PROTOCOL_ERROR"), ("missing-terminal", "PROTOCOL_ERROR"),
                                   ("unfinished-frame", "PROTOCOL_ERROR"), ("late-broken-eof", "ERROR"),
                                   ("timeout", "TIMEOUT"), ("error", "ERROR"), ("reject", "REJECTED")]:
                with self.subTest(mode=mode):
                    server.modes[mode] = mode
                    result = runner.call_chat(server.url, {}, mode, timeout=0.08)
                    self.assertEqual(result["status"], expected)
                    self.assertEqual(result["answer"], "中文回答")
                    self.assertIsNotNone(result["ttft_ms"])
                    self.assertTrue(result["protocol_errors"] or mode in {"error", "reject"})
        finally:
            server.close()

    def test_safe_url_no_secrets_or_external_http(self):
        for url in ["http://example.com/api", "https://u:p@example.com/api", "https://example.com/?token=x"]:
            with self.assertRaises(ValueError):
                runner.safe_base_url(url)
        self.assertEqual(runner.safe_base_url("http://[::1]:9090/"), "http://[::1]:9090")
        with self.assertRaisesRegex(ValueError, "credential"):
            runner.no_secrets({"model": {"api_key": "fixture"}})

    def test_login_fields_and_token_header_are_repo_contract(self):
        server = FixtureServer()
        args = runner.build_parser().parse_args(["--condition-id", "fixture", "--base-url", server.url])
        try:
            with patch.dict("os.environ", {"RAGENT_USERNAME": "fixture-user", "RAGENT_PASSWORD": "fixture-pass"}, clear=True):
                headers = runner.authenticate(args)
            self.assertEqual(headers, {"Authorization": "fixture-token"})
            self.assertEqual(server.login_calls, [{"username": "fixture-user", "password": "fixture-pass"}])
        finally:
            server.close()


if __name__ == "__main__":
    unittest.main()
