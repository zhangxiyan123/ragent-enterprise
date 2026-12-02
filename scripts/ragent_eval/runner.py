#!/usr/bin/env python3
"""Capture one /rag/eval/chat execution per turn; never send scoring labels.

No third-party dependencies. Dry runs are strictly offline. Runtime manifests
are operator declarations, not verification of the running server configuration.
"""
from __future__ import annotations

import argparse
import codecs
import getpass
import hashlib
import http.client
import ipaddress
import json
import os
import platform
import socket
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Iterable

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_SUITE = ROOT / "datasets/ragent_eval_v3_20261005/suite.json"
SCHEMA = "ragent.chat-evaluation.v1"
RUN_SCHEMA = "ragent.eval-run.v1"
SUCCESS = "SUCCESS"


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def canonical_hash(value: Any) -> str:
    return digest(json.dumps(value, ensure_ascii=False, sort_keys=True,
                             separators=(",", ":")).encode("utf-8"))


def load_object(path: Path) -> dict[str, Any]:
    value = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(value, dict):
        raise ValueError(f"{path.name}: expected a JSON object")
    return value


def frozen_artifact_hashes(suite_path: Path, inputs_path: Path, suite: dict[str, Any]) -> dict[str, str]:
    """Pin the sidecars that determine scoring, not only the user questions."""
    targets = {"suite_sha256": suite_path, "inputs_sha256": inputs_path}
    for field, hash_name in (("tool_schema_snapshot", "tool_schema_sha256"),
                             ("sources", "source_registry_sha256"),
                             ("protocol", "protocol_sha256")):
        reference = suite.get(field)
        if reference is None:
            continue
        if not isinstance(reference, str) or not reference:
            raise ValueError(f"suite: invalid {field} reference")
        targets[hash_name] = suite_path.parent / reference
    hashes = {name: digest(path.read_bytes()) for name, path in targets.items()}
    manifest_path = suite_path.with_name("manifest.json")
    if manifest_path.exists():
        manifest = load_object(manifest_path)
        entries = {entry["name"]: entry["sha256"] for entry in manifest.get("files", [])}
        for name, path in targets.items():
            # An explicitly selected external inputs file is frozen separately.
            if path.parent.resolve() != suite_path.parent.resolve():
                continue
            if entries.get(path.name) != hashes[name]:
                raise ValueError("dataset manifest hash missing/mismatch: " + path.name)
        hashes["manifest_sha256"] = digest(manifest_path.read_bytes())
    return hashes


def load_plan(suite_path: Path, inputs_path: Path | None = None,
              cases: Iterable[str] = (), limit: int = 0) -> tuple[list[dict[str, Any]], dict[str, str]]:
    """Validate inputs against frozen suite, then discard every label field."""
    suite = load_object(suite_path)
    inputs_path = inputs_path or suite_path.with_name("inputs.jsonl")
    inputs: dict[tuple[str, str], str] = {}
    for line_no, line in enumerate(inputs_path.read_text(encoding="utf-8-sig").splitlines(), 1):
        if not line.strip():
            raise ValueError(f"inputs.jsonl:{line_no}: empty row")
        value = json.loads(line)
        key = (str(value["case_id"]), str(value["turn_id"]))
        if key in inputs or not isinstance(value.get("question"), str) or not value["question"].strip():
            raise ValueError(f"inputs.jsonl:{line_no}: duplicate or invalid input")
        inputs[key] = value["question"]
    plan: list[dict[str, Any]] = []
    all_keys: set[tuple[str, str]] = set()
    all_cases: set[str] = set()
    for scenario in suite["scenarios"]:
        case_id = str(scenario["case_id"])
        if case_id in all_cases or not scenario["turns"]:
            raise ValueError("suite: duplicate case or empty scenario")
        all_cases.add(case_id)
        turns = []
        for turn in scenario["turns"]:
            key = (case_id, str(turn["turn_id"]))
            if key in all_keys or inputs.get(key) != turn["question"]:
                raise ValueError(f"suite/input question mismatch: {case_id} turn {key[1]}")
            all_keys.add(key)
            turns.append({"turn_id": turn["turn_id"], "question": inputs[key]})
        plan.append({"case_id": case_id, "module": scenario["module"], "turns": turns})
    if set(inputs) != all_keys:
        raise ValueError("inputs and suite have different turn keys")
    wanted = set(cases)
    if wanted - all_cases:
        raise ValueError("unknown cases: " + ", ".join(sorted(wanted - all_cases)))
    if wanted:
        plan = [scenario for scenario in plan if scenario["case_id"] in wanted]
    if limit:
        plan = plan[:limit]
    if not plan:
        raise ValueError("no scenarios selected")
    return plan, frozen_artifact_hashes(suite_path, inputs_path, suite)


class SSEParser:
    """Incremental UTF-8 parser supporting CR/LF, comments and multiline data."""
    def __init__(self, emit: Callable[[dict[str, Any]], None]):
        self.emit = emit
        self.decoder = codecs.getincrementaldecoder("utf-8-sig")("strict")
        self.buffer = ""
        self.event = "message"
        self.data: list[str] = []
        self.event_id: str | None = None
        self.open_frame = False

    def _line(self, line: str) -> None:
        if not line:
            if self.data:
                raw = "\n".join(self.data)
                try:
                    payload = json.loads(raw)
                except json.JSONDecodeError:
                    payload = raw
                row = {"event": self.event, "data": payload, "raw_data": raw}
                if self.event_id is not None:
                    row["id"] = self.event_id
                self.emit(row)
            self.event, self.data, self.open_frame = "message", [], False
            return
        if line.startswith(":"):
            return
        self.open_frame = True
        field, sep, value = line.partition(":")
        if sep and value.startswith(" "):
            value = value[1:]
        if field == "event":
            self.event = value or "message"
        elif field == "data":
            self.data.append(value)
        elif field == "id" and "\0" not in value:
            self.event_id = value

    def feed(self, chunk: bytes, final: bool = False) -> None:
        self.buffer += self.decoder.decode(chunk, final=final)
        while True:
            separators = [index for index in (self.buffer.find("\r"), self.buffer.find("\n")) if index >= 0]
            end = min(separators, default=-1)
            if end < 0:
                break
            if self.buffer[end] == "\r" and end == len(self.buffer) - 1 and not final:
                break
            width = 2 if self.buffer[end:end + 2] == "\r\n" else 1
            line, self.buffer = self.buffer[:end], self.buffer[end + width:]
            self._line(line)
        # SSE events are dispatched only at a blank line, never by EOF.
        if final and self.buffer:
            self._line(self.buffer)
            self.buffer = ""

    @property
    def unfinished(self) -> bool:
        return self.open_frame or bool(self.data) or bool(self.buffer)


def snapshot_errors(snapshot: Any, question: str, meta: Any,
                    requested_conversation: str | None) -> list[str]:
    if not isinstance(snapshot, dict):
        return ["missing_evaluation_snapshot"]
    errors = []
    required = {"schemaVersion", "captureId", "conversationId", "taskId", "traceId",
                "originalQuestion", "rewrittenQuestion", "subquestions", "responseMode",
                "guidance", "historyMetadata", "routes", "selectedContexts", "kbContext",
                "mcpContext", "toolCalls", "promptMessages", "captureComplete", "captureErrors"}
    errors.extend("missing_snapshot_field:" + key for key in sorted(required - snapshot.keys()))
    if snapshot.get("schemaVersion") != SCHEMA:
        errors.append("snapshot_schema_mismatch")
    if snapshot.get("originalQuestion") != question:
        errors.append("snapshot_question_mismatch")
    if snapshot.get("captureComplete") is not True:
        errors.append("capture_incomplete")
    if snapshot.get("captureErrors") != []:
        errors.append("capture_errors_or_missing")
    if not isinstance(meta, dict):
        errors.append("missing_meta")
    else:
        for key in ("conversationId", "taskId"):
            if not meta.get(key) or snapshot.get(key) != meta.get(key):
                errors.append("snapshot_meta_mismatch:" + key)
        if meta.get("traceId") and snapshot.get("traceId") != meta["traceId"]:
            errors.append("snapshot_meta_mismatch:traceId")
        if requested_conversation and meta.get("conversationId") != requested_conversation:
            errors.append("request_meta_conversation_mismatch")
    if not snapshot.get("captureId"):
        errors.append("missing_capture_id")
    for key in ("subquestions", "routes", "selectedContexts", "toolCalls", "promptMessages"):
        if not isinstance(snapshot.get(key), list):
            errors.append("invalid_snapshot_list:" + key)
    for key in ("guidance", "historyMetadata"):
        if not isinstance(snapshot.get(key), dict):
            errors.append("invalid_snapshot_object:" + key)
    if snapshot.get("responseMode") not in {"RAG", "GUIDANCE", "SYSTEM", "EMPTY", "ERROR"}:
        errors.append("invalid_response_mode")
    return errors


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, "redirect refused", headers, fp)


def safe_base_url(value: str) -> str:
    parsed = urllib.parse.urlsplit(value)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        raise ValueError("base URL must be HTTP(S)")
    if parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise ValueError("base URL must not contain credentials, query, or fragment")
    local = parsed.hostname.lower() == "localhost"
    try:
        local = local or ipaddress.ip_address(parsed.hostname).is_loopback
    except ValueError:
        pass
    if parsed.scheme == "http" and not local:
        raise ValueError("non-local endpoints require HTTPS")
    return value.rstrip("/")


def authenticate(args: argparse.Namespace) -> dict[str, str]:
    token = os.environ.get(args.token_env, "").strip()
    if token:
        return {"Authorization": token}
    username = os.environ.get(args.username_env, "").strip()
    password = os.environ.get(args.password_env, "")
    if args.prompt_login:
        username = username or getpass.getpass("Ragent username (hidden): ")
        password = password or getpass.getpass("Ragent password: ")
    if not username or not password:
        raise ValueError("authentication missing: set token or username/password environment variables")
    # AuthController/LoginRequest: POST {username,password}; LoginVO.token.
    request = urllib.request.Request(args.base_url + "/auth/login", method="POST",
        data=json.dumps({"username": username, "password": password}).encode("utf-8"),
        headers={"Content-Type": "application/json", "Accept": "application/json"})
    try:
        with urllib.request.build_opener(NoRedirect()).open(request, timeout=args.timeout) as response:
            payload = json.loads(response.read().decode("utf-8"))
    except (OSError, ValueError) as exc:
        raise ValueError("login failed (credentials and response body withheld)") from None
    if not isinstance(payload, dict):
        raise ValueError("login returned an invalid JSON object")
    if payload.get("code") not in (None, 0, "0", 200, "200"):
        raise ValueError("login rejected")
    data = payload.get("data", payload)
    token = data.get("token") if isinstance(data, dict) else None
    if not isinstance(token, str) or not token.strip():
        raise ValueError("login returned no token")
    return {"Authorization": token.strip()}


def call_chat(base_url: str, headers: dict[str, str], question: str,
              conversation_id: str | None = None, timeout: float = 180,
              deep_thinking: bool = False) -> dict[str, Any]:
    """Return partial capture on every transport failure, without retrying."""
    started = time.perf_counter()
    events: list[dict[str, Any]] = []
    parts: list[str] = []
    errors: list[str] = []
    meta = None
    snapshot = None
    terminal = None
    completion_payload = None
    finish_seen = False
    done_seen = False
    ttft = None
    status = SUCCESS

    def emit(event: dict[str, Any]) -> None:
        nonlocal meta, snapshot, terminal, completion_payload, finish_seen, done_seen, ttft, status
        event["received_ms"] = (time.perf_counter() - started) * 1000
        events.append(event)
        kind, payload = event["event"], event["data"]
        if kind in {"meta", "message", "evaluation", "finish", "cancel"} and not isinstance(payload, dict):
            errors.append("invalid_json_event:" + kind)
        if terminal and kind in {"meta", "evaluation"}:
            errors.append(kind + "_after_terminal")
        if kind == "meta":
            if meta is not None:
                errors.append("duplicate_meta")
            meta = payload
        elif kind == "message" and isinstance(payload, dict):
            if terminal:
                errors.append("message_after_terminal")
            if payload.get("type") == "response" and isinstance(payload.get("delta"), str) and payload["delta"]:
                if ttft is None:
                    ttft = event["received_ms"]
                parts.append(payload["delta"])
        elif kind == "evaluation":
            if snapshot is not None:
                errors.append("duplicate_evaluation")
            snapshot = payload
        elif kind == "finish":
            if terminal or finish_seen or done_seen:
                errors.append("finish_out_of_order_or_duplicate")
            if (not isinstance(payload, dict) or
                any(key not in {"messageId", "title"} for key in payload) or
                any(value is not None and not isinstance(value, str) for value in payload.values())):
                errors.append("invalid_finish_payload")
            completion_payload = payload
            finish_seen = True
            terminal = "finish"
        elif kind == "done":
            if done_seen:
                errors.append("duplicate_done")
            if payload != "[DONE]":
                errors.append("invalid_done_payload")
            if not finish_seen and status == SUCCESS:
                errors.append("done_without_finish")
            done_seen = True
            if status == SUCCESS:
                terminal = "done"
        elif kind == "complete":
            errors.append("unsupported_complete_event")
        elif kind in {"error", "reject", "cancel"}:
            if terminal:
                errors.append("multiple_terminal_events")
            terminal = kind
            if kind == "error":
                status = "ERROR"
            elif kind == "reject":
                status = "REJECTED"
            else:
                status = "CANCELLED"

    parser = SSEParser(emit)
    params = {"question": question, "deepThinking": str(deep_thinking).lower()}
    if conversation_id:
        params["conversationId"] = conversation_id
    request = urllib.request.Request(base_url + "/rag/eval/chat?" + urllib.parse.urlencode(params),
        headers={"Accept": "text/event-stream", "Cache-Control": "no-cache", **headers}, method="GET")
    clean_eof = False
    try:
        with urllib.request.build_opener(NoRedirect()).open(request, timeout=timeout) as response:
            if response.headers.get_content_type() != "text/event-stream":
                errors.append("unexpected_content_type")
                status = "PROTOCOL_ERROR"
            else:
                while True:
                    remaining = timeout - (time.perf_counter() - started)
                    if remaining <= 0:
                        raise TimeoutError()
                    # read1 returns available bytes rather than waiting for a whole SSE line.
                    sock = getattr(getattr(getattr(response, "fp", None), "raw", None), "_sock", None)
                    if sock is not None:
                        sock.settimeout(remaining)
                    chunk = response.read1(4096)
                    if not chunk:
                        if response.length not in (None, 0):
                            raise http.client.IncompleteRead(b"", response.length)
                        parser.feed(b"", final=True)
                        clean_eof = True
                        break
                    parser.feed(chunk)
    except (TimeoutError, socket.timeout):
        status = "TIMEOUT"
        errors.append("transport_timeout")
    except urllib.error.HTTPError as exc:
        status = "HTTP_ERROR"
        errors.append("http_status:" + str(exc.code))
    except urllib.error.URLError as exc:
        status = "TIMEOUT" if isinstance(exc.reason, (TimeoutError, socket.timeout)) else "ERROR"
        errors.append("transport_error:" + type(exc.reason).__name__)
    except (OSError, ValueError, http.client.HTTPException) as exc:
        status = "ERROR"
        errors.append("stream_error:" + type(exc).__name__)
    if parser.unfinished:
        errors.append("unterminated_sse_frame")
    if not clean_eof:
        errors.append("stream_did_not_end_cleanly")
    if not terminal:
        errors.append("missing_terminal_event")
    if status == SUCCESS and not finish_seen:
        errors.append("missing_finish_event")
    if status == SUCCESS and not done_seen:
        errors.append("missing_done_event")
    errors.extend(snapshot_errors(snapshot, question, meta, conversation_id))
    if status == SUCCESS and (terminal != "done" or errors):
        status = "PROTOCOL_ERROR"
    return {"answer": "".join(parts), "status": status, "ttft_ms": ttft,
            "total_latency_ms": (time.perf_counter() - started) * 1000,
            "conversation_id": meta.get("conversationId") if isinstance(meta, dict) else conversation_id,
            "task_id": meta.get("taskId") if isinstance(meta, dict) else None,
            "trace_id": snapshot.get("traceId") if isinstance(snapshot, dict) else None,
            "evaluation": snapshot, "protocol_errors": errors, "sse_events": events,
            "completion_payload": completion_payload,
            "continuation_safe": isinstance(completion_payload, dict) and
                isinstance(completion_payload.get("messageId"), str) and
                bool(completion_payload["messageId"].strip())}


def append_row(path: Path, row: dict[str, Any]) -> None:
    with path.open("a", encoding="utf-8", newline="\n") as stream:
        stream.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
        stream.flush()
        os.fsync(stream.fileno())


def read_journal(path: Path, recover: bool = False) -> list[dict[str, Any]]:
    if not path.exists():
        return []
    raw = path.read_bytes()
    if not raw:
        return []
    lines = raw.splitlines(keepends=True)
    rows = []
    valid_bytes = 0
    for index, line in enumerate(lines):
        try:
            row = json.loads(line.decode("utf-8"))
            if not isinstance(row, dict) or not line.endswith(b"\n"):
                raise ValueError("incomplete row")
        except (ValueError, UnicodeError):
            if index != len(lines) - 1 or not recover:
                raise ValueError(f"{path.name}: damaged row {index + 1}; use --recover-truncated-tail for a final partial row") from None
            archive = path.with_name(path.name + ".damaged-" + uuid.uuid4().hex)
            # Keep the exact old file, including the partial evidence, before repair.
            path.rename(archive)
            with path.open("xb") as stream:
                stream.write(raw[:valid_bytes])
                stream.flush()
                os.fsync(stream.fileno())
            append_row(path.with_name("recovery.jsonl"), {
                "record_type": "journal_tail_recovery", "file": path.name,
                "archive": archive.name, "archive_sha256": digest(raw), "at": utc_now()})
            break
        rows.append(row)
        valid_bytes += len(line)
    return rows


def no_secrets(value: Any) -> None:
    if isinstance(value, dict):
        for key, child in value.items():
            normalized = str(key).lower().replace("-", "_")
            if any(word in normalized for word in ("password", "secret", "authorization", "api_key", "access_token")):
                raise ValueError("configuration declarations must exclude credential fields")
            no_secrets(child)
    elif isinstance(value, list):
        for child in value:
            no_secrets(child)


def make_frozen(args: argparse.Namespace, plan: list[dict[str, Any]], hashes: dict[str, str]) -> dict[str, Any]:
    runtime = load_object(args.runtime_manifest) if args.runtime_manifest else {}
    condition = load_object(args.condition_config) if args.condition_config else {}
    no_secrets(runtime)
    no_secrets(condition)
    return {**hashes, "condition_id": args.condition_id, "base_url": args.base_url,
            "endpoint": "/rag/eval/chat", "deep_thinking": args.deep_thinking,
            "timeout_seconds": args.timeout, "plan": plan,
            "runtime_declaration": runtime, "condition_declaration": condition,
            "runtime_verified": False, "python_version": platform.python_version(),
            "runner_sha256": digest(Path(__file__).read_bytes())}


class RunStore:
    """Append-only turn results plus a pre-dispatch crash-recovery journal."""
    def __init__(self, directory: Path, frozen: dict[str, Any], resume: bool,
                 recover: bool = False, run_id: str | None = None):
        directory.mkdir(parents=True, exist_ok=True)
        self.directory = directory
        self.result_path = directory / "results.jsonl"
        self.attempt_path = directory / "attempts.jsonl"
        meta_path = directory / "run-meta.json"
        self.frozen = frozen
        if resume:
            if not meta_path.exists():
                raise ValueError("--resume requires run-meta.json; an empty output directory is not a resumable run")
            self.meta = load_object(meta_path)
            if self.meta.get("frozen_sha256") != canonical_hash(frozen) or self.meta.get("frozen") != frozen:
                raise ValueError("resume metadata mismatch (suite, input, selected scenarios or configuration changed)")
            if run_id and run_id != self.meta["run_id"]:
                raise ValueError("resume run-id mismatch")
        else:
            if any(path.exists() for path in (meta_path, self.result_path, self.attempt_path)):
                raise ValueError("output already contains a run; choose --resume or another output directory")
            self.meta = {"schema_version": RUN_SCHEMA, "run_id": run_id or str(uuid.uuid4()),
                         "created_at": utc_now(), "frozen_sha256": canonical_hash(frozen),
                         "frozen": frozen, "runtime_verified": False,
                         "selected_scenarios": len(frozen["plan"]),
                         "selected_turns": sum(len(s["turns"]) for s in frozen["plan"])}
            with meta_path.open("x", encoding="utf-8", newline="\n") as stream:
                json.dump(self.meta, stream, ensure_ascii=False, indent=2)
                stream.write("\n")
                stream.flush()
                os.fsync(stream.fileno())
        # A persistent exclusive lock prevents two runners from racing a conversation.
        self.lock_path = directory / "runner.lock"
        if self.lock_path.exists():
            old_lock = load_object(self.lock_path)
            pid = old_lock.get("pid")
            live = pid_is_alive(pid)
            if live or not recover:
                raise ValueError("runner.lock exists; ensure the old runner has stopped and use --recover-truncated-tail")
            self.lock_path.rename(directory / ("runner.lock.stale-" + uuid.uuid4().hex))
        with self.lock_path.open("x", encoding="utf-8") as stream:
            json.dump({"pid": os.getpid(), "run_id": self.meta["run_id"], "at": utc_now()}, stream)
            stream.flush()
            os.fsync(stream.fileno())
        try:
            self.rows = read_journal(self.result_path, recover)
            self.attempts = read_journal(self.attempt_path, recover)
            selected = {(s["case_id"], str(t["turn_id"])) for s in frozen["plan"] for t in s["turns"]}
            result_keys = set()
            for row in self.rows:
                self._identity(row, selected)
                if row.get("record_type") != "chat_eval" or row.get("status") not in {
                    "SUCCESS", "ERROR", "TIMEOUT", "REJECTED", "CANCELLED", "PROTOCOL_ERROR", "HTTP_ERROR", "PENDING"}:
                    raise ValueError("invalid result record type or status")
                key = (row["case_id"], str(row["turn_id"]), row["attempt_number"])
                if key in result_keys:
                    raise ValueError("duplicate result key in journal")
                result_keys.add(key)
            for entry in self.attempts:
                self._identity(entry, selected)
                if entry.get("record_type") != "attempt" or entry.get("phase") not in {"STARTED", "FINISHED"}:
                    raise ValueError("invalid attempt journal record")
        except BaseException:
            self.close()
            raise

    def _identity(self, row: dict[str, Any], selected: set[tuple[str, str]]) -> None:
        if (row.get("run_id") != self.meta["run_id"] or
            row.get("condition_id") != self.frozen["condition_id"] or
            row.get("suite_sha256") != self.frozen["suite_sha256"] or
            (row.get("case_id"), str(row.get("turn_id"))) not in selected or
            not isinstance(row.get("attempt_number"), int) or row["attempt_number"] < 1):
            raise ValueError("journal identity mismatch")
        scenario = next(s for s in self.frozen["plan"] if s["case_id"] == row["case_id"])
        turn = next(t for t in scenario["turns"] if str(t["turn_id"]) == str(row["turn_id"]))
        if row.get("question") != turn["question"] or row.get("module") != scenario["module"]:
            raise ValueError("journal question or module mismatch")

    def close(self) -> None:
        self.lock_path.unlink(missing_ok=True)

    def common(self, scenario: dict[str, Any], turn: dict[str, Any], attempt: int) -> dict[str, Any]:
        return {"record_type": "chat_eval", "run_id": self.meta["run_id"],
                "condition_id": self.frozen["condition_id"], "case_id": scenario["case_id"],
                "turn_id": turn["turn_id"], "module": scenario["module"],
                "question": turn["question"], "attempt_number": attempt,
                "suite_sha256": self.frozen["suite_sha256"]}

    def record(self, row: dict[str, Any]) -> None:
        append_row(self.result_path, row)
        self.rows.append(row)

    def journal(self, row: dict[str, Any], phase: str) -> None:
        entry = {**row, "record_type": "attempt", "phase": phase, "at": utc_now()}
        append_row(self.attempt_path, entry)
        self.attempts.append(entry)


def pid_is_alive(pid: Any) -> bool:
    if not isinstance(pid, int) or pid <= 0:
        return False
    if os.name == "nt":
        # os.kill(pid, 0) is not a safe existence probe on Windows.
        import ctypes
        from ctypes import wintypes
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        kernel.OpenProcess.restype = wintypes.HANDLE
        kernel.GetExitCodeProcess.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]
        kernel.CloseHandle.argtypes = [wintypes.HANDLE]
        handle = kernel.OpenProcess(0x1000, False, pid)
        if not handle:
            return ctypes.get_last_error() == 5  # Access denied: treat as live.
        try:
            code = wintypes.DWORD()
            return not kernel.GetExitCodeProcess(handle, ctypes.byref(code)) or code.value == 259
        finally:
            kernel.CloseHandle(handle)
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True


def pending_result(common: dict[str, Any], conversation: str | None, reason: str) -> dict[str, Any]:
    return {**common, "conversation_id": conversation, "task_id": None, "trace_id": None,
            "answer": "", "status": "PENDING", "ttft_ms": None, "total_latency_ms": None,
            "evaluation": None, "protocol_errors": [reason], "sse_events": [], "executed": False,
            "execution_state": "UNKNOWN_SERVER_COMPLETION" if reason == "interrupted_request_completion_unknown" else "NOT_DISPATCHED"}


def execute_plan(store: RunStore, headers: dict[str, str], restart_failed: bool = False,
                 transport: Callable[..., dict[str, Any]] = call_chat) -> dict[str, Any]:
    """Continue safe prefixes; after any failed/unknown turn stop that conversation."""
    frozen = store.frozen
    for scenario in frozen["plan"]:
        multi_turn = len(scenario["turns"]) > 1
        existing = [r for r in store.rows if r["case_id"] == scenario["case_id"]]
        journal = [r for r in store.attempts if r["case_id"] == scenario["case_id"]]
        attempt = max([r["attempt_number"] for r in existing + journal], default=1)
        latest = {str(r["turn_id"]): r for r in existing if r["attempt_number"] == attempt}
        starts = {str(r["turn_id"]) for r in journal if r["attempt_number"] == attempt and r["phase"] == "STARTED"}
        unresolved = starts - latest.keys()
        failed = bool(unresolved) or any(r["status"] != SUCCESS or
            (multi_turn and r.get("continuation_safe") is False) for r in latest.values())
        if failed and restart_failed:
            attempt += 1
            latest, unresolved, failed = {}, set(), False
        conversation = None
        blocked = failed
        for turn in scenario["turns"]:
            turn_key = str(turn["turn_id"])
            common = store.common(scenario, turn, attempt)
            if turn_key in latest:
                row = latest[turn_key]
                if row["status"] == SUCCESS and not blocked:
                    conversation = row["conversation_id"]
                elif row["status"] != SUCCESS:
                    blocked = True
                continue
            if blocked:
                reason = "interrupted_request_completion_unknown" if turn_key in unresolved else "prior_turn_failed_requires_scenario_restart"
                store.record(pending_result(common, conversation, reason))
                continue
            store.journal({**common, "conversation_id": conversation}, "STARTED")
            try:
                outcome = transport(frozen["base_url"], headers, turn["question"], conversation,
                                    frozen["timeout_seconds"], frozen["deep_thinking"])
            except Exception as exc:
                # Safe fallback for custom transport implementations; no blind retry.
                outcome = {**pending_result({}, conversation, "transport_exception:" + type(exc).__name__),
                           "status": "ERROR", "executed": True}
            row = {**common, **outcome, "executed": True, "recorded_at": utc_now()}
            store.record(row)
            store.journal({**common, "status": row["status"], "conversation_id": row["conversation_id"]}, "FINISHED")
            if row["status"] == SUCCESS and not (multi_turn and row.get("continuation_safe") is False):
                conversation = row["conversation_id"]
            else:
                blocked = True
            print(f"{row['status']} {scenario['case_id']} turn={turn['turn_id']} attempt={attempt}", flush=True)
    latest_by_key: dict[tuple[str, str], dict[str, Any]] = {}
    for row in store.rows:
        key = (row["case_id"], str(row["turn_id"]))
        if key not in latest_by_key or row["attempt_number"] >= latest_by_key[key]["attempt_number"]:
            latest_by_key[key] = row
    counts: dict[str, int] = {}
    for row in latest_by_key.values():
        counts[row["status"]] = counts.get(row["status"], 0) + 1
    return {"run_id": store.meta["run_id"], "selected_scenarios": store.meta["selected_scenarios"],
            "selected_turns": store.meta["selected_turns"], "latest_status_counts": counts,
            "total_attempt_rows": len(store.rows), "runtime_verified": False}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", type=Path, default=DEFAULT_SUITE)
    parser.add_argument("--inputs", type=Path, help="defaults to inputs.jsonl next to suite")
    parser.add_argument("--cases", nargs="+", default=[], help="case IDs; spaces or commas; preserves suite order")
    parser.add_argument("--limit", type=int, default=0, help="limit selected scenarios, never truncate a scenario")
    parser.add_argument("--condition-id", required=True)
    parser.add_argument("--base-url", default="http://127.0.0.1:9090/api/ragent")
    parser.add_argument("--output-dir", type=Path)
    parser.add_argument("--runtime-manifest", "--runtime-config", dest="runtime_manifest", type=Path,
                        help="operator-declared JSON configuration; required for a live run")
    parser.add_argument("--condition-config", type=Path, help="optional extra operator-declared condition JSON")
    parser.add_argument("--run-id")
    parser.add_argument("--timeout", type=float, default=180)
    parser.add_argument("--deep-thinking", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--restart-failed-scenarios", action="store_true",
                        help="with --resume: retain old attempts and rerun the whole failed scenario in a new conversation")
    parser.add_argument("--recover-truncated-tail", action="store_true",
                        help="with --resume: archive final partial journal records and stale lock before recovery")
    parser.add_argument("--token-env", default="RAGENT_TOKEN")
    parser.add_argument("--username-env", default="RAGENT_USERNAME")
    parser.add_argument("--password-env", default="RAGENT_PASSWORD")
    parser.add_argument("--prompt-login", action="store_true", help="use hidden terminal prompts for missing login credentials")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if not args.condition_id.strip() or args.limit < 0 or args.timeout <= 0:
        raise ValueError("condition-id must be nonempty; limit >= 0; timeout > 0")
    if (args.restart_failed_scenarios or args.recover_truncated_tail) and not args.resume:
        raise ValueError("recovery/restart options require --resume")
    args.base_url = safe_base_url(args.base_url)
    cases = [part for item in args.cases for part in item.split(",") if part]
    plan, hashes = load_plan(args.suite, args.inputs, cases, args.limit)
    frozen = make_frozen(args, plan, hashes)
    if args.dry_run:
        print(json.dumps({"record_type": "input_plan", "network_calls": 0,
                          "condition_id": args.condition_id, **hashes,
                          "scenarios": len(plan), "turns": sum(len(s["turns"]) for s in plan),
                          "runtime_verified": False, "plan": plan}, ensure_ascii=False, indent=2))
        return 0
    if not args.output_dir or not args.runtime_manifest:
        raise ValueError("live execution requires --output-dir and --runtime-manifest")
    store = RunStore(args.output_dir, frozen, args.resume, args.recover_truncated_tail, args.run_id)
    try:
        headers = authenticate(args)
        summary = execute_plan(store, headers, args.restart_failed_scenarios)
        print(json.dumps(summary, ensure_ascii=False))
        return 0 if summary["latest_status_counts"].get(SUCCESS, 0) == summary["selected_turns"] else 1
    finally:
        store.close()


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ValueError, OSError) as exc:
        print("RUN_FAILED: " + str(exc), file=sys.stderr)
        raise SystemExit(2)
