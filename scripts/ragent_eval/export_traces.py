#!/usr/bin/env python3
"""Read existing trace details only; never dispatch chat/eval/MCP requests.

Credentials are taken from the runner's environment variables or hidden prompts.
Only allowlisted node metadata and bounded, recursively scrubbed business payloads
are exported. The input result journal supplies case/turn/trace identities only.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import urllib.request
from pathlib import Path

import runner

DEFAULT_SELECT = ["RAG-B02:1", "ROUTE06:1", "MULTI02:1", "MULTI02:3"]
RUN_KEYS = ("traceId", "traceName", "entryMethod", "conversationId", "taskId",
            "status", "durationMs", "ttftMs", "question", "startTime", "endTime")
NODE_KEYS = ("nodeId", "parentNodeId", "depth", "nodeType", "nodeName", "className",
             "methodName", "status", "durationMs", "startTime", "endTime")
SENSITIVE = re.compile(r"token|secret|password|passwd|authorization|cookie|apikey|accesskey|privatekey|credential|headers", re.I)
INLINE_SECRET = re.compile(r"(?i)(?:bearer\s+\S+|(?:authorization|api[-_]?key|password|token|secret)\s*[:=]\s*[^\s,;}]+)")
PAYLOAD_KEYS = {"selectedChunks", "kind", "budget", "channels", "input", "output",
                "question", "rewrittenQuestion", "subquestions", "routes", "candidates",
                "clarificationRequired", "prompt", "toolId", "arguments", "result",
                "effectiveArguments", "status", "truncated", "originalLength", "payloadError"}
PAYLOAD_KEYS |= {"serviceChatCalls", "candidateClaims", "acceptedClaims"}


def scrub(value, depth=0):
    if depth > 10:
        return "[EXPORT_TRUNCATED]"
    if isinstance(value, dict):
        return {str(k): scrub(v, depth + 1) for k, v in value.items()
                if not SENSITIVE.search(re.sub(r"[^a-z0-9]", "", str(k).lower()))}
    if isinstance(value, list):
        return [scrub(v, depth + 1) for v in value[:100]]
    if isinstance(value, str):
        cleaned = INLINE_SECRET.sub("[REDACTED]", value)
        return cleaned if len(cleaned) <= 2048 else cleaned[:2048] + "[EXPORT_TRUNCATED]"
    return value


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--results", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--select", nargs="+", default=DEFAULT_SELECT, help="CASE:TURN identities")
    parser.add_argument("--base-url", default="http://127.0.0.1:9090/api/ragent")
    parser.add_argument("--timeout", type=float, default=30)
    parser.add_argument("--token-env", default="RAGENT_TOKEN")
    parser.add_argument("--username-env", default="RAGENT_USERNAME")
    parser.add_argument("--password-env", default="RAGENT_PASSWORD")
    parser.add_argument("--prompt-login", action="store_true")
    args = parser.parse_args()
    args.base_url = runner.safe_base_url(args.base_url)
    if args.output.exists():
        raise ValueError("output already exists; choose a new path to preserve prior evidence")
    selected = set(args.select)
    rows = {}
    source_bytes = args.results.read_bytes()
    for line in source_bytes.decode("utf-8-sig").splitlines():
        row = json.loads(line)
        key = f"{row.get('case_id')}:{row.get('turn_id')}"
        if key in selected:
            rows[key] = row
    if selected - rows.keys():
        raise ValueError("selected identities absent from result journal")
    headers = runner.authenticate(args)
    opener = urllib.request.build_opener(runner.NoRedirect())
    traces = []
    for identity in args.select:
        row = rows[identity]
        trace_id = str(row.get("trace_id", ""))
        if not re.fullmatch(r"[0-9]+", trace_id):
            raise ValueError("selected result has invalid trace identity")
        endpoint = "/rag/traces/runs/" + trace_id
        try:
            request = urllib.request.Request(args.base_url + endpoint, headers=headers)
            with opener.open(request, timeout=args.timeout) as response:
                fetched = json.loads(response.read().decode("utf-8"))
        except Exception:
            raise ValueError("trace read failed; response and authentication details withheld") from None
        if fetched.get("code") not in (None, 0, "0", 200, "200"):
            raise ValueError("trace read rejected; response withheld")
        detail = fetched.get("data", {})
        run = detail.get("run", {})
        if run.get("traceId") != trace_id or not isinstance(detail.get("nodes"), list):
            raise ValueError("trace response identity/structure mismatch")
        nodes = []
        for node in detail["nodes"]:
            metadata = scrub({k: node.get(k) for k in NODE_KEYS})
            payload = node.get("extraData")
            if payload:
                try:
                    parsed = json.loads(payload)
                    if isinstance(parsed, dict):
                        metadata["business_payload"] = scrub({k: v for k, v in parsed.items() if k in PAYLOAD_KEYS})
                        metadata["payload_omitted_keys"] = [k for k in parsed if k not in PAYLOAD_KEYS and not SENSITIVE.search(k)]
                    else:
                        metadata["business_payload"] = {"unavailable": "non-object payload omitted"}
                except (ValueError, TypeError):
                    metadata["business_payload"] = {"unavailable": "invalid JSON payload omitted"}
            else:
                metadata["business_payload"] = None
            nodes.append(metadata)
        traces.append({"case_id": row["case_id"], "turn_id": row["turn_id"],
                       "source_endpoint": endpoint, "fetched_at": runner.utc_now(),
                       "run": scrub({k: run.get(k) for k in RUN_KEYS}), "nodes": nodes})
    export = {"schema_version": "ragent.trace-export.v1", "exported_at": runner.utc_now(),
              "base_url": args.base_url, "source_results": args.results.as_posix(),
              "source_results_sha256": hashlib.sha256(source_bytes).hexdigest(),
              "evidence_source": "live_trace_detail_api",
              "request_policy": "authentication POST plus existing trace GET only; no chat/eval/MCP",
              "payload_policy": "allowlisted metadata/business keys; credentials, identity fields and headers omitted",
              "traces": traces}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(export, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
    print(json.dumps({"output": args.output.as_posix(), "traces": len(traces),
                      "nodes": sum(len(t["nodes"]) for t in traces)}, ensure_ascii=False))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError) as exc:
        print("TRACE_EXPORT_FAILED: " + str(exc), file=sys.stderr)
        raise SystemExit(2)
