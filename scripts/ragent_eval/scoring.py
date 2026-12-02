"""Score V3 Gold against evidence captured by the SAME Chat execution.

Offline by default. Formal semantic/relevance labels require human annotations or
the explicitly enabled judge; anchor and quote matches are diagnostics only.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import statistics
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

try:
    from .judge import (JudgeError, OpenAICompatibleJudge, PROMPT_SHA256,
                        PROMPT_VERSION, canonical_hash)
except ImportError:  # Also support `python scripts/ragent_eval/scoring.py ...`.
    from judge import (JudgeError, OpenAICompatibleJudge, PROMPT_SHA256,
                       PROMPT_VERSION, canonical_hash)

SNAPSHOT_SCHEMA = "ragent.chat-evaluation.v1"
ANNOTATION_SCHEMA = "ragent.eval.annotation.v1"
SCORE_SCHEMA = "ragent.eval.scores.v1"
STATUSES = {"PASS", "FAIL", "UNKNOWN"}


def read_json(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8-sig"))


def read_jsonl(path: Path) -> list[dict]:
    rows = []
    for line_number, line in enumerate(path.read_text(encoding="utf-8-sig").splitlines(), 1):
        if not line.strip():
            continue
        try:
            row = json.loads(line)
        except ValueError as exc:
            raise ValueError(f"{path.name}:{line_number}: invalid JSON") from exc
        if not isinstance(row, dict):
            raise ValueError(f"{path.name}:{line_number}: expected object")
        rows.append(row)
    return rows


def suite_hash(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def frozen_artifact_hashes(suite_path: Path, suite: dict, meta: dict | None) -> dict:
    """Verify frozen scoring sidecars before loading their contents."""
    frozen = (meta or {}).get("frozen", {})
    actual = {}
    for field, hash_name in (("tool_schema_snapshot", "tool_schema_sha256"),
                             ("sources", "source_registry_sha256"), ("protocol", "protocol_sha256")):
        reference = suite.get(field)
        if reference is None:
            if hash_name in frozen:
                raise ValueError("frozen sidecar reference missing: " + field)
            continue
        if not isinstance(reference, str) or not reference:
            raise ValueError("invalid suite sidecar reference: " + field)
        actual[hash_name] = suite_hash(suite_path.parent / reference)
        if hash_name in frozen and frozen[hash_name] != actual[hash_name]:
            raise ValueError("run-meta sidecar hash mismatch: " + hash_name)
    manifest_path = suite_path.with_name("manifest.json")
    if manifest_path.exists() or "manifest_sha256" in frozen:
        actual["manifest_sha256"] = suite_hash(manifest_path)
        if "manifest_sha256" in frozen and frozen["manifest_sha256"] != actual["manifest_sha256"]:
            raise ValueError("run-meta sidecar hash mismatch: manifest_sha256")
    return actual


def verdict(status: str, reason: str, **extra) -> dict:
    return {"status": status, "reason": reason, **extra}


def all_verdicts(items: list[dict], reason: str = "all required checks passed") -> dict:
    failed = [i["reason"] for i in items if i["status"] == "FAIL"]
    unknown = [i["reason"] for i in items if i["status"] not in {"PASS", "FAIL"}]
    if failed:
        return verdict("FAIL", "; ".join(failed))
    if unknown or not items:
        return verdict("UNKNOWN", "; ".join(unknown) or "no required checks available")
    return verdict("PASS", reason)


def facts(gold: dict) -> list[dict]:
    return [{**f, "fact_id": str(f.get("id", f"F{i}"))}
            for i, f in enumerate(gold.get("required_facts", []), 1)]


def behavior_specs(scenario: dict, turn: dict) -> list[dict]:
    gold = turn["gold"]
    requirements = list(gold.get("answer_requirements", []))
    requirements.append("遵循预期动作和澄清缺项；明确问题不无谓澄清；边界题不误执行或伪称操作成功。")
    requirements.append("区分各事实来源和适用范围，引用如存在应支持所关联事实。")
    if scenario.get("requires_same_conversation") or scenario.get("module") == "multiturn":
        requirements.append("改写与回答保留历史实体、时间和约束；纠正替换旧条件，任务切换不串带旧参数。")
    return [{"behavior_id": f"B{i}", "text": text}
            for i, text in enumerate(requirements, 1)]


def evidence_units(gold: dict) -> list[dict]:
    optional_ids = {str(f.get("id")) for f in gold.get("required_facts", [])
                    if f.get("required", True) is False}
    return [u for u in gold.get("evidence_units", [])
            if u.get("required", True) is not False and str(u["unit_id"]) not in optional_ids]


def evidence_digest(record: dict) -> str:
    return canonical_hash({"evaluation": record.get("evaluation"),
                           "question": record.get("question"),
                           "conversation_id": record.get("conversation_id"),
                           "task_id": record.get("task_id"), "trace_id": record.get("trace_id")})


def annotation_identity(record: dict) -> dict:
    snapshot = record.get("evaluation") or {}
    return {"schema_version": ANNOTATION_SCHEMA,
            **{k: record.get(k) for k in ("run_id", "condition_id", "case_id", "turn_id",
                                        "attempt_number", "suite_sha256")},
            "capture_id": snapshot.get("captureId"),
            "answer_sha256": hashlib.sha256(str(record.get("answer", "")).encode("utf-8")).hexdigest(),
            "evidence_sha256": evidence_digest(record)}


def record_key(record: dict) -> tuple:
    return (record.get("run_id"), record.get("condition_id"), record.get("case_id"),
            str(record.get("turn_id")), record.get("attempt_number", 1))


def validate_snapshot(record: dict, turn: dict) -> list[str]:
    errors = []
    snapshot = record.get("evaluation")
    if record.get("record_type") != "chat_eval":
        errors.append("not a same-Chat chat_eval record (legacy /eval evidence rejected)")
    if not isinstance(snapshot, dict) or snapshot.get("schemaVersion") != SNAPSHOT_SCHEMA:
        return errors + ["missing/unsupported same-Chat evaluation snapshot"]
    if not snapshot.get("captureId"):
        errors.append("missing captureId")
    for snapshot_field, record_field in (("taskId", "task_id"), ("conversationId", "conversation_id"), ("traceId", "trace_id")):
        if record.get(record_field) and snapshot.get(snapshot_field) != record[record_field]:
            errors.append(snapshot_field + " does not match this Chat record")
    if snapshot.get("captureComplete") is not True:
        errors.append("captureComplete is not true")
    if snapshot.get("captureErrors"):
        errors.append("snapshot captureErrors: " + str(snapshot["captureErrors"]))
    if record.get("protocol_errors"):
        errors.append("runner protocol_errors: " + str(record["protocol_errors"]))
    if record.get("question") != turn["question"] or snapshot.get("originalQuestion") != turn["question"]:
        errors.append("original question does not match frozen Gold turn")
    for field in ("routes", "selectedContexts", "toolCalls", "promptMessages"):
        if not isinstance(snapshot.get(field), list):
            errors.append("snapshot field missing/not a list: " + field)
    for route in snapshot.get("routes", []) if isinstance(snapshot.get("routes"), list) else []:
        if not isinstance(route, dict) or not isinstance(route.get("candidates"), list) or any(not isinstance(c, dict) for c in route.get("candidates", [])):
            errors.append("malformed route/candidate capture")
    if isinstance(snapshot.get("toolCalls"), list) and any(not isinstance(c, dict) for c in snapshot["toolCalls"]):
        errors.append("malformed tool call capture")
    ids = []
    for ctx in snapshot.get("selectedContexts", []):
        if not isinstance(ctx, dict) or not ctx.get("id") or not isinstance(ctx.get("text"), str):
            errors.append("selected context lacks id/full text")
        else:
            ids.append(str(ctx["id"]))
    if len(ids) != len(set(ids)):
        errors.append("duplicate selected context IDs")
    return errors


def normalized_argument(value: Any, schema: dict) -> Any:
    if schema.get("type") == "integer" and not isinstance(value, bool):
        try:
            parsed = int(value)
            if isinstance(value, float) and value != parsed:
                return value
            if isinstance(value, str) and str(parsed) != value.strip():
                return value
            return parsed
        except (ValueError, TypeError):
            pass
    return value


def argument_check(expected: dict, call: dict, schemas: dict) -> dict:
    actual = call.get("arguments")
    if isinstance(actual, str):
        try:
            actual = json.loads(actual)
        except ValueError:
            return verdict("UNKNOWN", "tool arguments are not captured as valid JSON")
    if not isinstance(actual, dict):
        return verdict("UNKNOWN", "tool arguments are missing")
    properties = schemas.get(expected["tool_id"], {}).get("properties", {})
    required = expected.get("required_args", {})
    effective = dict(actual)
    for name, prop in properties.items():
        if "default" in prop and name not in effective:
            effective[name] = prop["default"]
    issues = []
    for name, wanted in required.items():
        got = normalized_argument(effective.get(name), properties.get(name, {}))
        if properties.get(name, {}).get("type") == "integer" and isinstance(effective.get(name), bool):
            issues.append(f"{name}: boolean is not an integer parameter")
            continue
        if got != normalized_argument(wanted, properties.get(name, {})):
            issues.append(f"{name}: expected {wanted!r}, got {effective.get(name)!r}")
    for name, value in actual.items():
        if name in required:
            continue
        prop = properties.get(name, {})
        if prop.get("type") == "integer" and isinstance(value, bool):
            issues.append(f"{name}: boolean is not an integer parameter")
            continue
        if "default" in prop and normalized_argument(value, prop) == prop["default"]:
            continue
        issues.append(f"unrequested/nondefault argument {name}={value!r}")
    return verdict("FAIL" if issues else "PASS", "; ".join(issues) or "all specified args and defaults match",
                   effective_arguments=effective)


def tool_checks(gold: dict, snapshot: dict, schemas: dict, mcp_enabled: bool = True) -> dict:
    expected = gold.get("expected_tools", [])
    calls = snapshot.get("toolCalls", [])
    expected_ids = [x["tool_id"] for x in expected]
    actual_ids = [x.get("toolId") for x in calls]
    choice = verdict("PASS" if Counter(expected_ids) == Counter(actual_ids) else "FAIL",
                     "expected tools=" + repr(expected_ids) + "; actual executed tools=" + repr(actual_ids))
    matched, args, execution = [], [], []
    unused = list(enumerate(calls))
    for exp in expected:
        match = next(((i, c) for i, c in unused if c.get("toolId") == exp["tool_id"]), None)
        if match is None:
            args.append(verdict("FAIL", "missing call " + exp["tool_id"]))
            execution.append(verdict("FAIL", "missing call " + exp["tool_id"]))
            continue
        index, call = match
        unused.remove(match)
        arg = argument_check(exp, call, schemas)
        args.append(arg)
        result = call.get("result")
        raw_available = isinstance(result, dict) and isinstance(result.get("content"), list)
        expected_outcome = exp.get("expected_execution_outcome", "SUCCESS_OR_SUCCESS_EMPTY")
        outcome = str(call.get("outcome", "")).upper()
        if not raw_available:
            exec_v = verdict("UNKNOWN", "same-call raw result missing")
        elif expected_outcome == "TOOL_ERROR_UNSUPPORTED_CITY":
            # An arbitrary error must not become a correct unsupported-city boundary.
            error_type = str(call.get("errorType", "")).upper()
            if result.get("isError") is True and (error_type == "UNSUPPORTED_CITY" or outcome == expected_outcome):
                exec_v = verdict("PASS", "expected unsupported-city error captured")
            elif result.get("isError") is False:
                exec_v = verdict("FAIL", "expected unsupported-city error, got success")
            else:
                exec_v = verdict("UNKNOWN", "tool error lacks typed unsupported-city evidence; behavior judge required")
        elif result.get("isError") is True or outcome in {"ERROR", "FAILED", "TIMEOUT"}:
            exec_v = verdict("FAIL", "incidental tool failure: " + outcome)
        elif result.get("isError") is False and outcome in {"SUCCESS", "SUCCESS_EMPTY", "SUCCESS_WITH_ZERO_MATCHES"}:
            exec_v = verdict("PASS", "same-call tool executed successfully; semantic empty/count check remains")
        else:
            exec_v = verdict("UNKNOWN", "execution outcome is not explicit")
        execution.append(exec_v)
        matched.append({"call_index": index, "tool_id": exp["tool_id"], "arguments": arg,
                        "execution": exec_v, "raw_output_available": raw_available})
    no_tools = verdict("PASS", "no tool execution expected or observed")
    return {"selection": choice, "arguments": all_verdicts(args) if expected else no_tools,
            "execution": all_verdicts(execution) if expected else no_tools,
            "calls": matched, "raw_output_available": all(c["raw_output_available"] for c in matched) and
                len(matched) == len(expected), "declared_mcp_enabled": mcp_enabled,
            "condition_inconsistency": mcp_enabled is False and bool(calls)}


def route_check(gold: dict, snapshot: dict, tool: dict) -> dict:
    """Predictions are diagnostics; only explicitly executed scopes prove routing."""
    winners = []
    ambiguous = []
    for route in snapshot.get("routes", []):
        candidates = route.get("candidates", [])
        selected = [c for c in candidates if c.get("selected") is True]
        if not selected and candidates:
            scores = [c.get("score") for c in candidates]
            if all(isinstance(s, (int, float)) for s in scores):
                maximum = max(scores)
                selected = [c for c in candidates if c["score"] == maximum]
            elif len(candidates) == 1:
                selected = candidates
        if len(selected) != 1:
            ambiguous.append(route.get("question", "unknown branch"))
        else:
            winners.append(selected[0])
    required_collections = {k["collection"] for k in gold.get("required_kb", [])}
    predicted_collections = {c.get("collection") for c in winners if str(c.get("kind", "")).upper() == "KB" and c.get("collection")}
    predicted_tools = {c.get("toolId") for c in winners if str(c.get("kind", "")).upper() in {"MCP", "TOOL"} and c.get("toolId")}
    scope_captured = isinstance(snapshot.get("executedKbCollections"), list)
    actual_collections = set(snapshot.get("executedKbCollections") or [])
    actual_sources = {c.get("collection") for c in snapshot.get("selectedContexts", []) if c.get("collection")}
    expected_tools = {e["tool_id"] for e in gold.get("expected_tools", [])}
    # A tool execution is definitive even when its route candidate was not captured.
    actual_tools = {c.get("toolId") for c in snapshot.get("toolCalls", [])}
    prediction = verdict("UNKNOWN" if ambiguous else "PASS" if predicted_collections == required_collections and predicted_tools == expected_tools else "FAIL",
                         "top scored candidate per branch; prediction only, not execution",
                         predicted_collections=sorted(predicted_collections), predicted_tools=sorted(predicted_tools),
                         candidate_winners=winners, leaf_top1_verified=False)
    common = {"prediction_diagnostic": prediction, "actual_selected_context_collections": sorted(actual_sources),
              "executed_kb_scope_captured": scope_captured}
    action = gold.get("expected_action")
    mode = snapshot.get("responseMode")
    guidance = snapshot.get("guidance") or {}
    needless = bool(guidance.get("clarificationRequired")) and action != "CLARIFY"
    if needless:
        return verdict("FAIL", "clear request received unnecessary clarification", needless_clarification=True, **common)
    if action == "CLARIFY":
        if actual_tools or actual_collections or snapshot.get("selectedContexts"):
            return verdict("FAIL", "clarification request prematurely executed business retrieval/tool", needless_clarification=False, **common)
        if mode != "GUIDANCE" or guidance.get("clarificationRequired") is not True:
            return verdict("FAIL", "required clarification missing", needless_clarification=False, **common)
        return verdict("PASS", "clarification mode without execution; missing-slot semantics require labels", needless_clarification=False, **common)
    if action == "SYSTEM":
        okay = mode == "SYSTEM" and not actual_tools and not actual_collections and not snapshot.get("selectedContexts")
        return verdict("PASS" if okay else "FAIL", "system capability mode without business execution" if okay else "incorrect system mode/business execution", needless_clarification=False, **common)
    if action == "UNSUPPORTED_ACTION":
        okay = not actual_tools and not actual_collections and not snapshot.get("selectedContexts")
        return verdict("PASS" if okay else "FAIL", "unsupported action did not execute" if okay else "unsupported action triggered business execution", needless_clarification=False, **common)
    if actual_tools != expected_tools:
        return verdict("FAIL", f"logical tool routing mismatch: expected {sorted(expected_tools)}, got {sorted(actual_tools)}", needless_clarification=False, **common)
    if required_collections and not scope_captured:
        return verdict("UNKNOWN", "executed KB collection scope absent; candidates are predictions only", needless_clarification=False, **common)
    extra = actual_collections - required_collections
    missing = required_collections - actual_collections
    if extra:
        return verdict("FAIL", "unexpected logical KB collections: " + repr(sorted(extra)), needless_clarification=False, **common)
    if missing:
        if ambiguous or not winners:
            return verdict("UNKNOWN", "cannot identify executed KB routes; missing " + repr(sorted(missing)), needless_clarification=False, **common)
        return verdict("FAIL", "missing required logical KB collections: " + repr(sorted(missing)), needless_clarification=False, **common)
    if ambiguous:
        return verdict("UNKNOWN", "route candidate winner ambiguous: " + repr(ambiguous), needless_clarification=False, **common)
    return verdict("PASS", "all explicitly executed logical branches match by collection/tool; no leaf-ID claim", needless_clarification=False, **common)


def tool_result_specs(gold: dict, snapshot: dict) -> list[dict]:
    """Explicit semantic checks needed for a typed outcome absent from the raw protocol."""
    remaining = list(enumerate(snapshot.get("toolCalls", [])))
    specs = []
    for expected in gold.get("expected_tools", []):
        match = next(((i, c) for i, c in remaining if c.get("toolId") == expected["tool_id"]), None)
        if match is None:
            continue
        remaining.remove(match)
        if expected.get("expected_execution_outcome") == "TOOL_ERROR_UNSUPPORTED_CITY":
            index, _ = match
            specs.append({"call_index": index, "tool_id": expected["tool_id"],
                          "expected_execution_outcome": expected["expected_execution_outcome"],
                          "rule": "Assess this exact raw error semantically: unsupported requested city is valid; unrelated service/transport/auth errors fail. Tool and args must match before credit."})
    return specs


def judge_payload(scenario: dict, turn: dict, record: dict, prior: list[dict], tools: dict) -> dict:
    return {"prompt_version": PROMPT_VERSION, "case_id": scenario["case_id"],
            "turn_id": turn["turn_id"], "original_question": turn["question"],
            "gold": turn["gold"], "facts": facts(turn["gold"]),
            "behaviors": behavior_specs(scenario, turn), "evidence_units": evidence_units(turn["gold"]),
            "tool_result_specs": tool_result_specs(turn["gold"], record.get("evaluation") or {}),
            "answer": record.get("answer", ""), "same_chat": record.get("evaluation"),
            "prior_turns": [{"turn_id": r.get("turn_id"), "question": r.get("question"),
                             "answer": r.get("answer"), "same_chat": r.get("evaluation")} for r in prior],
            "deterministic_tool_checks": tools,
            "tool_output_comparison_allowed": tools["selection"]["status"] == "PASS" and
                tools["arguments"]["status"] == "PASS" and tools["raw_output_available"]}


def validate_labels(labels: dict, payload: dict) -> list[str]:
    errors = []
    if not isinstance(labels, dict):
        return ["labels must be object"]
    def object_value(value):
        return value if isinstance(value, dict) else {}

    def item_valid(item: Any, label: str):
        if not isinstance(item, dict) or item.get("status") not in STATUSES or not isinstance(item.get("reason"), str) or not item["reason"].strip():
            errors.append(label + " needs PASS/FAIL/UNKNOWN and nonempty reason")

    def exact_items(key: str, id_key: str, expected: list[str], source=labels):
        items = source.get(key)
        if not isinstance(items, list):
            errors.append(key + " missing/not a list")
            return []
        observed = [str(i.get(id_key)) for i in items if isinstance(i, dict)]
        if Counter(observed) != Counter(expected):
            errors.append(key + " IDs must cover supplied IDs exactly once")
        for item in items:
            item_valid(item, key)
        return items

    exact_items("facts", "fact_id", [f["fact_id"] for f in payload["facts"]])
    exact_items("behaviors", "behavior_id", [b["behavior_id"] for b in payload["behaviors"]])
    item_valid(labels.get("unsupported_assertions"), "unsupported_assertions")
    if not isinstance(object_value(labels.get("unsupported_assertions")).get("assertions"), list):
        errors.append("unsupported_assertions.assertions must be a list")
    for field in ("source", "context"):
        item_valid(object_value(labels.get("faithfulness")).get(field), "faithfulness." + field)
    item_valid(labels.get("citation_support"), "citation_support")
    specs = payload.get("tool_result_specs", [])
    if specs or "tool_results" in labels:
        result_labels = labels.get("tool_results")
        if not isinstance(result_labels, list):
            errors.append("tool_results missing/not a list for required semantic tool results")
        else:
            expected_identity = [(s["call_index"], s["tool_id"]) for s in specs]
            actual_identity = []
            for item in result_labels:
                item_valid(item, "tool_results")
                if not isinstance(item, dict):
                    continue
                if not isinstance(item.get("call_index"), int) or isinstance(item.get("call_index"), bool) or not isinstance(item.get("tool_id"), str):
                    errors.append("tool_results call_index/tool_id must identify actual same-call capture")
                    continue
                actual_identity.append((item["call_index"], item["tool_id"]))
            if Counter(actual_identity) != Counter(expected_identity):
                errors.append("tool_results must cover supplied call_index/tool_id pairs exactly once")
    retrieval = labels.get("retrieval")
    if not isinstance(retrieval, dict):
        errors.append("retrieval missing/not object")
        return errors
    contexts = payload["same_chat"].get("selectedContexts", [])
    ids = [str(c["id"]) for c in contexts]
    units = exact_items("evidence_units", "unit_id", [str(u["unit_id"]) for u in payload["evidence_units"]], retrieval)
    relevance = exact_items("contexts", "context_id", ids, retrieval)
    for item in relevance:
        if isinstance(item, dict) and not isinstance(item.get("redundant"), bool):
            errors.append("context redundancy must be boolean")
    for unit in units:
        if not isinstance(unit, dict):
            continue
        sets = unit.get("support_sets")
        if not isinstance(sets, list) or any(not isinstance(s, list) or not s or any(str(x) not in ids for x in s) for s in sets):
            errors.append("evidence support_sets must contain nonempty sets of actual context IDs")
        if unit.get("status") == "PASS" and not sets:
            errors.append("PASS evidence unit needs actual supporting context IDs")
    return errors


def semantic_score(labels: dict | None, payload: dict, label_error: str | None = None) -> dict:
    required = [f for f in payload["facts"] if f.get("required", True)]
    if labels is None:
        return {"status": "UNKNOWN", "reason": label_error or "no semantic judge/human annotation configured",
                "fact_coverage": None, "required_fact_count": len(required),
                "passed_required_facts": None, "labels": None}
    errors = validate_labels(labels, payload)
    if errors:
        return {"status": "UNKNOWN", "reason": "invalid semantic labels: " + "; ".join(errors),
                "fact_coverage": None, "required_fact_count": len(required),
                "passed_required_facts": None, "labels": labels, "validation_errors": errors}
    wanted = {f["fact_id"] for f in required}
    fact_labels = [f for f in labels["facts"] if f["fact_id"] in wanted]
    checks = [*fact_labels, *labels["behaviors"], *labels.get("tool_results", []), labels["unsupported_assertions"],
              labels["faithfulness"]["source"], labels["faithfulness"]["context"], labels["citation_support"]]
    overall = all_verdicts(checks, "all required semantic facts, behaviors, extras, faithfulness and citations passed")
    known = all(f["status"] != "UNKNOWN" for f in fact_labels)
    passed = sum(f["status"] == "PASS" for f in fact_labels)
    return {**overall, "fact_coverage": passed / len(required) if required and known else None,
            "required_fact_count": len(required), "passed_required_facts": passed if known else None,
            "labels": labels}


def retrieval_score(scenario: dict, turn: dict, snapshot: dict, semantic: dict, top_ks: list[int]) -> dict:
    eligible = scenario.get("include_in_clean_retrieval_metrics") is True
    units = evidence_units(turn["gold"])
    contexts = snapshot.get("selectedContexts", [])
    result = {"eligible": eligible, "exclusion_reason": scenario.get("clean_retrieval_exclusion_reason")
              or (None if eligible else "not a clean answerable retrieval scenario"),
              "necessary_unit_count": len(units), "at_k": {}}
    if not eligible or not units:
        if eligible and not units:
            result["exclusion_reason"] = "missing necessary evidence units"
        return result
    if len(snapshot.get("subquestions") or []) > 1 and snapshot.get("contextRankingSemantics") != "GLOBAL_RANKED":
        full_snapshot = {**snapshot, "subquestions": []}
        full_k = max(1, len(contexts))
        full = retrieval_score(scenario, turn, full_snapshot, semantic, [full_k])["at_k"][str(full_k)]
        result["all_selected_contexts"] = {**full, "metric_semantics": "EvidenceCoverage over all actual selected contexts; not global Recall@K"}
        result["at_k"] = {str(k): {"status": "UNKNOWN", "reason": "PER_SUBQUESTION_RANK_NOT_GLOBAL",
            "EvidenceRecall": None, "EvidenceComplete": None, "ContextPrecision": None,
            "InvalidContextRatio": None, "redundancy_ratio": None,
            "empty_result": not contexts, "actual_context_count": None,
            "diagnostic_policy": "flat multi-branch order is not a global rank"} for k in top_ks}
        return result
    labels = semantic.get("labels") if not semantic.get("validation_errors") else None
    unit_labels = {str(u["unit_id"]): u for u in (labels or {}).get("retrieval", {}).get("evidence_units", [])}
    context_labels = {str(c["context_id"]): c for c in (labels or {}).get("retrieval", {}).get("contexts", [])}
    for k in top_ks:
        selected = contexts[:k]
        ids = {str(c["id"]) for c in selected}
        anchors = {str(x) for u in units for x in u.get("known_support_chunk_ids", [])}
        anchor_hits = sum(bool(ids.intersection({str(x) for x in u.get("known_support_chunk_ids", [])})) for u in units)
        supported = 0
        unknown = 0
        for unit in units:
            label = unit_labels.get(str(unit["unit_id"]))
            if not selected:
                continue
            if label is None or label["status"] == "UNKNOWN":
                unknown += 1
            elif label["status"] == "PASS":
                support_sets = label.get("support_sets", [])
                if any(set(map(str, group)).issubset(ids) for group in support_sets):
                    supported += 1
                else:
                    # Non-exhaustive positive labels don't prove absence of other support at smaller K.
                    unknown += 1
        rel = [context_labels.get(str(c["id"])) for c in selected]
        precision_known = bool(selected) and all(c is not None and c["status"] != "UNKNOWN" for c in rel)
        precision = sum(c["status"] == "PASS" for c in rel) / len(selected) if precision_known else None
        result["at_k"][str(k)] = {"status": "SCORED" if unknown == 0 else "UNKNOWN",
            "EvidenceRecall": supported / len(units) if unknown == 0 else None,
            "EvidenceComplete": int(supported == len(units)) if unknown == 0 else None,
            "ContextPrecision": precision,
            "InvalidContextRatio": 1 - precision if precision is not None else None,
            "redundancy_ratio": sum(c["redundant"] for c in rel) / len(selected) if precision_known else None,
            "empty_result": not selected, "actual_context_count": len(selected),
            "supported_units": supported, "unknown_units": unknown,
            "anchor_hit_unit_count_diagnostic": anchor_hits,
            "anchor_any_hit_diagnostic": bool(ids & anchors),
            "diagnostic_policy": "anchor IDs are non-exhaustive; anchor hits are not EvidenceRecall"}
    return result


def score_turn(scenario: dict, turn: dict, record: dict | None, schemas: dict,
               annotations: dict | None = None, judge=None, top_ks=None,
               prior=None, mcp_enabled=True) -> dict:
    base = {"schema_version": SCORE_SCHEMA, "case_id": scenario["case_id"],
            "turn_id": turn["turn_id"], "module": scenario["module"],
            "question": turn["question"], "planned": True,
            "executed": record is not None and record.get("executed", record.get("status") != "PENDING") is True,
            "summary_extension": scenario.get("summary_extension", False)}
    if record is None:
        return {**base, "status": "MISSING", "overall": verdict("UNKNOWN", "planned turn not executed"),
                "failure_attribution": ["missing_turn"], "scorable": False,
                "semantic": {"status": "UNKNOWN", "reason": "planned turn not executed"},
                "retrieval": {"eligible": scenario.get("include_in_clean_retrieval_metrics") is True,
                              "at_k": {}}, "latency": {}}
    if not base["executed"]:
        return {**base, "status": "PENDING", "overall": verdict("UNKNOWN", "planned turn pending/not dispatched"),
                "failure_attribution": ["pending_turn"], "scorable": False,
                "semantic": {"status": "UNSCORABLE", "reason": "planned turn pending/not dispatched"},
                "retrieval": {"eligible": scenario.get("include_in_clean_retrieval_metrics") is True,
                              "at_k": {}}, "latency": {}}
    base.update({k: record.get(k) for k in ("run_id", "condition_id", "attempt_number",
                                           "conversation_id", "task_id", "trace_id")})
    base["answer"] = record.get("answer", "")
    base["status"] = record.get("status", "PROTOCOL_ERROR")
    base["latency"] = {"ttft_ms": record.get("ttft_ms"), "total_latency_ms": record.get("total_latency_ms")}
    capture_errors = validate_snapshot(record, turn)
    attribution = []
    if base["status"] != "SUCCESS":
        attribution.append("runtime_" + str(base["status"]).lower())
    if capture_errors:
        attribution.append("invalid_same_chat_capture")
        overall = verdict("FAIL" if base["status"] != "SUCCESS" else "UNKNOWN", "; ".join(capture_errors))
        return {**base, "overall": overall, "capture_errors": capture_errors,
                "failure_attribution": attribution, "scorable": base["status"] != "SUCCESS",
                "semantic": {"status": "UNSCORABLE", "reason": "; ".join(capture_errors)},
                "retrieval": {"eligible": scenario.get("include_in_clean_retrieval_metrics") is True,
                              "at_k": {}}, "annotation_identity": annotation_identity(record)}
    snapshot = record["evaluation"]
    tools = tool_checks(turn["gold"], snapshot, schemas, mcp_enabled)
    routing = route_check(turn["gold"], snapshot, tools)
    payload = judge_payload(scenario, turn, record, prior or [], tools)
    annotation = (annotations or {}).get(record_key(record))
    label_error = None
    labels = None
    label_source = "none"
    if annotation is not None:
        identity = annotation_identity(record)
        mismatches = [key for key, value in identity.items() if annotation.get(key) != value]
        if mismatches:
            raise ValueError("annotation identity/hash mismatch " + scenario["case_id"] + ": " + ", ".join(mismatches))
        labels = annotation.get("verdict")
        label_source = "human_annotation"
    elif judge is not None:
        label_source = "llm_judge"
        try:
            labels = judge.evaluate(payload)
        except JudgeError as exc:
            label_error = str(exc)
            attribution.append("judge_failure")
    semantic = semantic_score(labels, payload, label_error)
    if labels is not None and not semantic.get("validation_errors"):
        result_verdicts = {(item["call_index"], item["tool_id"]): item for item in labels.get("tool_results", [])}
        for call in tools["calls"]:
            label = result_verdicts.get((call["call_index"], call["tool_id"]))
            allowed = (tools["selection"]["status"] == "PASS" and call["arguments"]["status"] == "PASS"
                       and call["raw_output_available"] and call["execution"]["status"] == "UNKNOWN")
            if label is not None and allowed:
                call["execution"] = verdict(label["status"], "same-call semantic execution verdict: " + label["reason"],
                                             judgment_source=label_source)
        if tools["calls"] and len(tools["calls"]) == len(turn["gold"].get("expected_tools", [])):
            tools["execution"] = all_verdicts([call["execution"] for call in tools["calls"]])
    if turn["gold"].get("expected_tools"):
        if tools["selection"]["status"] != "PASS" or tools["arguments"]["status"] != "PASS":
            semantic["tool_output_oracle"] = verdict("UNSCORABLE", "same-call output comparison gated: tool/args must match first")
        elif not tools["raw_output_available"]:
            semantic["tool_output_oracle"] = verdict("UNSCORABLE", "same-call raw tool output absent")
        else:
            semantic["tool_output_oracle"] = verdict(semantic["status"], "semantic tool-output fields checked in required behaviors: " + semantic["reason"])
    checks = [tools["selection"], tools["arguments"], tools["execution"], semantic]
    # Overall task completion does not certify an uncaptured KB execution scope.
    # Known wrong routing/needless clarification still fails the task.
    if routing["status"] == "FAIL":
        checks.append(routing)
    if base["status"] != "SUCCESS":
        checks.append(verdict("FAIL", "base Chat execution was " + str(base["status"])))
    overall = all_verdicts(checks)
    for key, item in [("routing", routing), ("tool_selection", tools["selection"]),
                      ("tool_arguments", tools["arguments"]), ("tool_execution", tools["execution"]),
                      ("semantic_answer", semantic)]:
        if item["status"] != "PASS":
            attribution.append(key + "_" + item["status"].lower())
    return {**base, "overall": overall, "capture_errors": [], "routing": routing,
            "tools": tools, "semantic": semantic, "label_source": label_source,
            "retrieval": retrieval_score(scenario, turn, snapshot, semantic, top_ks or [1, 5]),
            "failure_attribution": attribution, "scorable": overall["status"] in {"PASS", "FAIL"},
            "annotation_identity": annotation_identity(record)}


def annotation_template(scenario: dict, turn: dict, record: dict) -> dict:
    unknown = lambda: verdict("UNKNOWN", "TODO: human must assess complete semantics")
    contexts = (record.get("evaluation") or {}).get("selectedContexts", [])
    return {**annotation_identity(record), "annotator": "TODO", "verdict": {
        "facts": [{"fact_id": f["fact_id"], **unknown()} for f in facts(turn["gold"])],
        "behaviors": [{"behavior_id": b["behavior_id"], **unknown()} for b in behavior_specs(scenario, turn)],
        "unsupported_assertions": {**unknown(), "assertions": []},
        "faithfulness": {"source": unknown(), "context": unknown()},
        "citation_support": unknown(),
        "tool_results": [{"call_index": spec["call_index"], "tool_id": spec["tool_id"], **unknown()}
                         for spec in tool_result_specs(turn["gold"], record.get("evaluation") or {})],
        "retrieval": {"evidence_units": [{"unit_id": str(u["unit_id"]), **unknown(), "support_sets": []}
                                           for u in evidence_units(turn["gold"])],
                      "contexts": [{"context_id": str(c["id"]), **unknown(), "redundant": False}
                                   for c in contexts]}}}


def selection_scenarios(suite: dict, meta: dict | None) -> list[dict]:
    frozen_plan = (meta or {}).get("frozen", {}).get("plan")
    if frozen_plan is not None:
        if not isinstance(frozen_plan, list) or not frozen_plan:
            raise ValueError("run-meta frozen.plan must be nonempty list")
        expected = {s["case_id"]: s for s in suite["scenarios"]}
        selected = []
        seen = set()
        for plan_scene in frozen_plan:
            case_id = plan_scene.get("case_id")
            if case_id not in expected or case_id in seen:
                raise ValueError("unknown/duplicate case in run-meta frozen.plan")
            seen.add(case_id)
            scenario = expected[case_id]
            if plan_scene.get("module") != scenario["module"]:
                raise ValueError("run-meta plan module mismatch")
            turns = {str(t["turn_id"]): t for t in scenario["turns"]}
            actual_turns = []
            for plan_turn in plan_scene.get("turns", []):
                key = str(plan_turn.get("turn_id"))
                if key not in turns or plan_turn.get("question") != turns[key]["question"]:
                    raise ValueError("run-meta frozen turn differs from Gold")
                actual_turns.append(turns[key])
            if not actual_turns or len({str(t["turn_id"]) for t in actual_turns}) != len(actual_turns):
                raise ValueError("run-meta empty/duplicate planned turns")
            selected.append({**scenario, "turns": actual_turns})
        return selected
    selection = (meta or {}).get("selection") or {}
    if isinstance(selection, list):
        selection = {"case_ids": selection}
    case_ids = selection.get("case_ids") or selection.get("cases")
    modules = selection.get("modules")
    scenarios = [s for s in suite["scenarios"] if (not case_ids or s["case_id"] in case_ids)
                 and (not modules or s["module"] in modules)]
    turn_keys = selection.get("turn_keys") or selection.get("expected_turns")
    if turn_keys:
        wanted = set()
        for key in turn_keys:
            if isinstance(key, dict):
                wanted.add((key["case_id"], str(key["turn_id"])))
            elif isinstance(key, (list, tuple)) and len(key) == 2:
                wanted.add((key[0], str(key[1])))
            else:
                case, turn = str(key).rsplit(":", 1)
                wanted.add((case, turn))
        scenarios = [{**s, "turns": [t for t in s["turns"] if (s["case_id"], str(t["turn_id"])) in wanted]}
                     for s in scenarios]
        scenarios = [s for s in scenarios if s["turns"]]
    if not scenarios:
        raise ValueError("run-meta selection does not select any suite turns")
    return scenarios


def choose_attempts(rows: list[dict], scenarios: list[dict]) -> tuple[dict, list[dict]]:
    """Latest attempt covering a scenario; never combine turns across attempts."""
    grouped = defaultdict(lambda: defaultdict(dict))
    for row in rows:
        attempt = row.get("attempt_number", 1)
        if not isinstance(attempt, int) or isinstance(attempt, bool) or attempt < 1:
            raise ValueError("attempt_number must be a positive integer")
        key = str(row["turn_id"])
        target = grouped[row["case_id"]][attempt]
        if key in target:
            raise ValueError("duplicate record in same scenario attempt: " + str(record_key(row)))
        target[key] = row
    chosen, audit = {}, []
    for scenario in scenarios:
        expected = {str(t["turn_id"]) for t in scenario["turns"]}
        attempts = grouped.get(scenario["case_id"], {})
        complete = [a for a, turns in attempts.items() if expected.issubset(turns) and
                    all(turns[key].get("executed", turns[key].get("status") != "PENDING") is True for key in expected)]
        attempt = max(complete) if complete else max(attempts, default=None)
        chosen[scenario["case_id"]] = attempts.get(attempt, {})
        audit.append({"case_id": scenario["case_id"], "selected_attempt": attempt,
                      "complete": attempt in complete if attempt is not None else False,
                      "observed_attempts": sorted(attempts), "policy": "latest complete scenario attempt; else latest incomplete"})
        selected = chosen[scenario["case_id"]]
        conversations = {r.get("conversation_id") for r in selected.values() if r.get("conversation_id")}
        if (scenario.get("requires_same_conversation") or scenario["module"] == "multiturn") and len(conversations) > 1:
            raise ValueError("multi-turn attempt uses multiple conversation IDs: " + scenario["case_id"])
    return chosen, audit


def quantile(values: list[float], q: float) -> float | None:
    if not values:
        return None
    values = sorted(values)
    return values[max(0, math.ceil(q * len(values)) - 1)]


def metric_summary(items: list[dict], accessor) -> dict:
    states = Counter()
    for row in items:
        state = accessor(row)
        states[state if state in {"PASS", "FAIL"} else "UNKNOWN"] += 1
    n = len(items)
    return {"planned": n, "executed": sum(i.get("executed", False) for i in items),
            "scorable": states["PASS"] + states["FAIL"], "passed": states["PASS"],
            "failed": states["FAIL"], "unknown": states["UNKNOWN"],
            "verified_pass_rate_planned": states["PASS"] / n if n else None,
            "pass_rate_scorable_diagnostic": states["PASS"] / (states["PASS"] + states["FAIL"])
                if states["PASS"] + states["FAIL"] else None}


def aggregate_turns(items: list[dict], top_ks: list[int]) -> dict:
    overall = metric_summary(items, lambda r: r["overall"]["status"])
    overall["runtime_status"] = dict(Counter(r.get("status", "MISSING") for r in items))
    overall["failure_attribution"] = dict(Counter(a for r in items for a in r.get("failure_attribution", [])))
    overall["dimensions"] = {
        "routing": metric_summary(items, lambda r: r.get("routing", {}).get("status", "UNKNOWN")),
        "semantic_answer": metric_summary(items, lambda r: r.get("semantic", {}).get("status", "UNKNOWN"))}

    def semantic_dimension(row, category, child=None):
        semantic = row.get("semantic", {})
        if semantic.get("validation_errors"):
            return "UNKNOWN"
        labels = semantic.get("labels") or {}
        item = labels.get(category) or {}
        if child:
            item = item.get(child) or {}
        return item.get("status", "UNKNOWN")

    # These are categorical verdict pass rates, not RAGAS claim-level scores.
    for name, category, child in (("source_groundedness", "faithfulness", "source"),
                                  ("context_faithfulness", "faithfulness", "context"),
                                  ("citation_support", "citation_support", None),
                                  ("no_unsupported_assertions", "unsupported_assertions", None)):
        overall["dimensions"][name] = metric_summary(
            items, lambda row, category=category, child=child: semantic_dimension(row, category, child))
    fact_values = [row.get("semantic", {}).get("fact_coverage") for row in items]
    known_facts = [value for value in fact_values if isinstance(value, (int, float))
                   and not isinstance(value, bool) and math.isfinite(value)]
    overall["required_fact_coverage"] = {
        "planned": len(items), "scorable": len(known_facts), "unknown": len(items) - len(known_facts),
        "macro_mean_scored": statistics.fmean(known_facts) if known_facts else None,
        "semantics": "macro required-fact coverage from validated human/judge labels; not an answer pass rate"}
    tools = [r for r in items if r.get("tools", {}).get("calls") or r.get("expected_tool_count", 0)]
    for key in ("selection", "arguments", "execution"):
        overall["dimensions"]["tool_" + key] = metric_summary(tools, lambda r: r.get("tools", {}).get(key, {}).get("status", "UNKNOWN"))
    latency = {}
    for subset_name, subset in (("success", [r for r in items if r.get("status") == "SUCCESS"]),
                                ("error", [r for r in items if r.get("executed") and r.get("status") != "SUCCESS"])):
        latency[subset_name] = {}
        for field in ("ttft_ms", "total_latency_ms"):
            values = [r.get("latency", {}).get(field) for r in subset]
            values = [float(v) for v in values if isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v) and v >= 0]
            latency[subset_name][field] = {"n": len(values), "missing": len(subset) - len(values),
                                         "p50": quantile(values, .5), "p95": quantile(values, .95)}
    overall["latency_ms"] = latency
    eligible = [r for r in items if r.get("retrieval", {}).get("eligible")]
    overall["retrieval"] = {"planned_eligible": len(eligible), "excluded": len(items) - len(eligible),
                            "excluded_cases": [{"case_id": r["case_id"], "turn_id": r["turn_id"],
                                                "reason": r.get("retrieval", {}).get("exclusion_reason")} for r in items if r not in eligible],
                            "at_k": {}}
    for k in top_ks:
        entry = {"planned": len(eligible)}
        for metric in ("EvidenceRecall", "EvidenceComplete", "ContextPrecision", "InvalidContextRatio", "redundancy_ratio"):
            values = [r["retrieval"].get("at_k", {}).get(str(k), {}).get(metric) for r in eligible]
            known = [v for v in values if v is not None]
            entry[metric] = {"macro_mean_scored": statistics.fmean(known) if known else None,
                             "scorable": len(known), "unknown": len(values) - len(known),
                             "macro_mean_planned_lower_bound": sum(known) / len(values) if values else None}
        empty = [r["retrieval"].get("at_k", {}).get(str(k), {}).get("empty_result") for r in eligible]
        entry["empty_results"] = sum(v is True for v in empty)
        entry["empty_result_observed_n"] = sum(v is not None for v in empty)
        overall["retrieval"]["at_k"][str(k)] = entry
    multi_context = [r for r in eligible if "all_selected_contexts" in r.get("retrieval", {})]
    overall["retrieval"]["all_selected_contexts_multi_branch"] = {"planned": len(multi_context)}
    for metric in ("EvidenceRecall", "EvidenceComplete", "ContextPrecision", "InvalidContextRatio"):
        values = [r["retrieval"]["all_selected_contexts"].get(metric) for r in multi_context]
        known = [v for v in values if v is not None]
        name = {"EvidenceRecall": "EvidenceCoverage", "EvidenceComplete": "EvidenceComplete"}.get(metric, metric)
        overall["retrieval"]["all_selected_contexts_multi_branch"][name] = {
            "macro_mean_scored": statistics.fmean(known) if known else None,
            "scorable": len(known), "unknown": len(values) - len(known)}
    clear = [r for r in items if r.get("expected_action") != "CLARIFY"]
    overall["needless_clarification"] = {"planned_clear_requests": len(clear),
        "detected": sum(r.get("routing", {}).get("needless_clarification") is True for r in clear),
        "unknown": sum("routing" not in r for r in clear)}
    return overall


def score_dataset(suite: dict, suite_sha256: str, rows: list[dict], *, meta=None,
                  annotations=None, judge=None, top_ks=None, condition=None, run_id=None,
                  schemas=None, artifact_hashes=None) -> tuple[list[dict], dict]:
    top_ks = sorted(set(top_ks or [1, 5]))
    if any(k < 1 for k in top_ks):
        raise ValueError("top-k must be positive")
    selected = [r for r in rows if (condition is None or r.get("condition_id") == condition)
                and (run_id is None or r.get("run_id") == run_id)]
    conditions = {r.get("condition_id") for r in selected}
    runs = {r.get("run_id") for r in selected}
    if len(conditions) > 1:
        raise ValueError("multiple conditions: select --condition; conditions must not be pooled")
    if len(runs) > 1:
        raise ValueError("multiple runs: select --run-id; runs must not be pooled")
    frozen = (meta or {}).get("frozen", {})
    selected_condition = next(iter(conditions), condition or (meta or {}).get("condition_id") or frozen.get("condition_id"))
    selected_run = next(iter(runs), run_id or (meta or {}).get("run_id"))
    if meta:
        if (meta.get("suite_sha256") or frozen.get("suite_sha256")) != suite_sha256:
            raise ValueError("run-meta suite_sha256 mismatch")
        for key, value in (("condition_id", selected_condition), ("run_id", selected_run)):
            meta_value = meta.get(key) or frozen.get(key)
            if meta_value is not None and value is not None and meta_value != value:
                raise ValueError("run-meta " + key + " mismatch")
        if meta.get("frozen_sha256") and meta["frozen_sha256"] != canonical_hash(frozen):
            raise ValueError("run-meta frozen configuration hash mismatch")
    for r in selected:
        if r.get("suite_sha256") != suite_sha256:
            raise ValueError("results suite_sha256 missing/mismatch")
    planned = selection_scenarios(suite, meta)
    suite_turns = {(s["case_id"], str(t["turn_id"])): (s, t) for s in suite["scenarios"] for t in s["turns"]}
    for r in selected:
        if (r.get("case_id"), str(r.get("turn_id"))) not in suite_turns:
            raise ValueError("unknown result case/turn")
        if r.get("module") != suite_turns[(r["case_id"], str(r["turn_id"]))][0]["module"]:
            raise ValueError("result module does not match Gold")
    chosen, attempt_audit = choose_attempts(selected, planned)
    annotation_map = {}
    for a in annotations or []:
        if a.get("suite_sha256") != suite_sha256:
            raise ValueError("annotation suite_sha256 mismatch")
        if a.get("run_id") != selected_run or a.get("condition_id") != selected_condition:
            continue
        key = record_key(a)
        if key in annotation_map:
            raise ValueError("duplicate annotations for result")
        annotation_map[key] = a
    configuration = (meta or {}).get("condition") or (meta or {}).get("configuration") or frozen.get("condition_declaration") or {}
    mcp_enabled = configuration.get("mcp_enabled", configuration.get("mcpEnabled", True)) is not False
    scores, scenes = [], []
    for scenario in planned:
        scene_scores, prior = [], []
        for turn in scenario["turns"]:
            record = chosen[scenario["case_id"]].get(str(turn["turn_id"]))
            score = score_turn(scenario, turn, record, schemas or {}, annotation_map, judge,
                               top_ks, prior, mcp_enabled)
            score["expected_tool_count"] = len(turn["gold"].get("expected_tools", []))
            score["expected_action"] = turn["gold"].get("expected_action")
            score["run_id"] = selected_run
            score["condition_id"] = selected_condition
            scores.append(score)
            scene_scores.append(score)
            if record:
                prior.append(record)
        scene_overall = all_verdicts([r["overall"] for r in scene_scores], "all planned key turns passed")
        summary_effect = "NOT_APPLICABLE"
        if scenario.get("summary_extension"):
            summary_effect = "UNVERIFIED"
        scenes.append({"case_id": scenario["case_id"], "module": scenario["module"],
                       "summary_extension": scenario.get("summary_extension", False),
                       "planned": True, "executed": all(r["executed"] for r in scene_scores),
                       "observed_turns": sum(r["executed"] for r in scene_scores),
                       "planned_turns": len(scene_scores), "overall": scene_overall,
                       "summary_effect": summary_effect,
                       "summary_reason": "messageCount/summaryPresent alone cannot verify first-turn eviction and summary loading" if summary_effect == "UNVERIFIED" else None})
    modules = sorted({s["module"] for s in planned})
    summary = {"schema_version": SCORE_SCHEMA, "suite_sha256": suite_sha256,
               "dataset_id": suite.get("dataset_id"), "run_id": selected_run,
               "condition_id": selected_condition, "condition_configuration": configuration,
               "condition_configuration_sha256": canonical_hash(configuration) if configuration else None,
               "condition_configuration_verified": False,
               "condition_configuration_declared": bool(configuration),
               "runtime_declaration": frozen.get("runtime_declaration") or {},
               "runtime_verified": frozen.get("runtime_verified", False),
               "frozen_run_configuration_sha256": (meta or {}).get("frozen_sha256"),
               "scoring_configuration": {"top_k": top_ks, "artifact_hashes": artifact_hashes or {},
                   "tool_schema_sha256": (artifact_hashes or {}).get("tool_schema_sha256"),
                   "judge": judge.configuration if judge else
                   {"provider": "offline-human" if annotations else "none", "prompt_version": PROMPT_VERSION,
                    "prompt_sha256": PROMPT_SHA256}},
               "planned_suite_scenarios": len(suite["scenarios"]),
               "planned_suite_turns": sum(len(s["turns"]) for s in suite["scenarios"]),
               "selection_from_run_meta": bool(meta),
               "subset_note": "run-meta selection defines planned denominator" if meta else
                   "No run-meta selection: full suite remains planned, even when results are a subset",
               "turns": aggregate_turns(scores, top_ks),
               "scenarios": metric_summary(scenes, lambda s: s["overall"]["status"]),
               "scene_scores": scenes,
               "modules": {m: {"turns": aggregate_turns([s for s in scores if s["module"] == m], top_ks),
                                "scenarios": metric_summary([s for s in scenes if s["module"] == m], lambda s: s["overall"]["status"])} for m in modules},
               "multiturn": {"short": metric_summary([s for s in scenes if s["module"] == "multiturn" and not s["summary_extension"]], lambda s: s["overall"]["status"]),
                             "summary_extension": metric_summary([s for s in scenes if s["summary_extension"]], lambda s: s["overall"]["status"]),
                             "summary_effect_verified": 0,
                             "summary_effect_unverified": sum(s["summary_extension"] for s in scenes)},
               "attempt_policy": "latest complete scenario attempt, else latest incomplete; no mixing of turns, runs or conditions",
               "attempt_audit": attempt_audit,
               "observed_input_rows": len(selected),
               "unscored_turns": [{"case_id": s["case_id"], "turn_id": s["turn_id"],
                                    "reason": s["semantic"]["reason"]} for s in scores if s["semantic"]["status"] not in {"PASS", "FAIL"}],
               "unscored_dimensions": [{"case_id": s["case_id"], "turn_id": s["turn_id"],
                   "dimensions": {name: value.get("reason") for name, value in
                       [("overall_task", s["overall"]), ("answer", s["semantic"]), ("executed_routing", s.get("routing", verdict("UNKNOWN", "capture unavailable"))),
                        ("tool_selection", s.get("tools", {}).get("selection", verdict("UNKNOWN", "capture unavailable"))),
                        ("tool_args", s.get("tools", {}).get("arguments", verdict("UNKNOWN", "capture unavailable"))),
                        ("tool_execution", s.get("tools", {}).get("execution", verdict("UNKNOWN", "capture unavailable")))]
                       if value.get("status") not in {"PASS", "FAIL"}}} for s in scores
                   if s["overall"]["status"] not in {"PASS", "FAIL"} or s.get("routing", {}).get("status") == "UNKNOWN"],
               "interpretation": "Overall task completion checks answer/behavior/actual tools and known routing failures; it does not certify UNKNOWN KB execution routing. All planned items stay in denominators. Verified pass rate is a lower bound when UNKNOWN exists. Scored-only rates and anchor hits are diagnostics; no real performance is inferred from offline fixtures."}
    summary["scoring_configuration_sha256"] = canonical_hash(summary["scoring_configuration"])
    return scores, summary


def render_report(scores: list[dict], summary: dict) -> str:
    lines = ["# Ragent V3 scoring report", "", f"Run: {summary['run_id']} · Condition: {summary['condition_id']}",
             f"Suite SHA-256: `{summary['suite_sha256']}`", "", summary["subset_note"] + ".",
             f"Full suite: {summary['planned_suite_scenarios']} scenarios / {summary['planned_suite_turns']} turns.",
             "", "Attempts: " + summary["attempt_policy"] + ".", "", summary["interpretation"], "",
             "| Scope | Planned | Executed | Scorable | Pass | Fail | Unknown | Verified pass / planned |",
             "|---|---:|---:|---:|---:|---:|---:|---:|"]
    for label, metrics in [("All turns", summary["turns"]), ("All scenarios", summary["scenarios"]),
                           *[(m + " turns", v["turns"]) for m, v in summary["modules"].items()],
                           *[(m + " scenarios", v["scenarios"]) for m, v in summary["modules"].items()],
                           ("Short multi scenarios", summary["multiturn"]["short"]),
                           ("Summary extension scenarios", summary["multiturn"]["summary_extension"])]:
        rate = metrics["verified_pass_rate_planned"]
        lines.append(f"| {label} | {metrics['planned']} | {metrics['executed']} | {metrics['scorable']} | {metrics['passed']} | {metrics['failed']} | {metrics['unknown']} | {rate:.4f} |" if rate is not None else
                     f"| {label} | 0 | 0 | 0 | 0 | 0 | 0 | NA |")
    lines.extend(["", "Summary effectiveness: " + str(summary["multiturn"]["summary_effect_unverified"]) +
                  " extension scenarios UNVERIFIED; capture counts alone do not prove first-turn eviction.",
                  "", "## Dimensions and retrieval", "", "```json", json.dumps({"dimensions": summary["turns"]["dimensions"],
                  "retrieval": summary["turns"]["retrieval"], "latency_ms": summary["turns"]["latency_ms"]}, ensure_ascii=False, indent=2), "```",
                  "", "## Per-turn reasons", "", "| Case | Turn | Runtime | Overall | Reason / attribution |", "|---|---:|---|---|---|"])
    for score in scores:
        reason = score["overall"]["reason"].replace("|", "\\|").replace("\n", " ")
        lines.append(f"| {score['case_id']} | {score['turn_id']} | {score['status']} | {score['overall']['status']} | {reason} |")
    lines.extend(["", "## Configuration and unknowns", "", "```json", json.dumps({k: summary[k] for k in
        ("condition_configuration", "condition_configuration_sha256", "scoring_configuration", "scoring_configuration_sha256", "attempt_audit", "unscored_turns", "unscored_dimensions")}, ensure_ascii=False, indent=2), "```", ""])
    return "\n".join(lines)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", type=Path, required=True)
    parser.add_argument("--results", type=Path)
    parser.add_argument("--run-meta", type=Path)
    parser.add_argument("--annotations", type=Path)
    parser.add_argument("--output-dir", type=Path, default=Path("artifacts/ragent-eval-scores"))
    parser.add_argument("--condition")
    parser.add_argument("--run-id")
    parser.add_argument("--top-k", nargs="+", type=int, default=[1, 5])
    parser.add_argument("--judge", choices=["none", "openai-compatible"], default="none")
    parser.add_argument("--judge-base-url", default=os.environ.get("RAGENT_JUDGE_BASE_URL"))
    parser.add_argument("--judge-model", default=os.environ.get("RAGENT_JUDGE_MODEL"))
    parser.add_argument("--judge-key-env", default="RAGENT_JUDGE_API_KEY")
    parser.add_argument("--judge-timeout", type=float, default=60)
    parser.add_argument("--write-annotation-template", type=Path)
    parser.add_argument("--dry-run", action="store_true", help="validate suite/selection and report plan without model calls")
    return parser


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    try:
        suite = read_json(args.suite)
        sha256 = suite_hash(args.suite)
        if suite.get("schema_version") != "ragent.eval.gold.v3":
            raise ValueError("unsupported suite schema")
        meta = read_json(args.run_meta) if args.run_meta else None
        artifact_hashes = frozen_artifact_hashes(args.suite, suite, meta)
        if args.dry_run:
            planned = selection_scenarios(suite, meta)
            if meta and (meta.get("suite_sha256") or meta.get("frozen", {}).get("suite_sha256")) != sha256:
                raise ValueError("run-meta suite_sha256 mismatch")
            print(json.dumps({"dry_run": True, "suite_sha256": sha256,
                              "planned_scenarios": len(planned), "planned_turns": sum(len(s["turns"]) for s in planned),
                              "judge_enabled": False, "semantic_labels_required": True}, ensure_ascii=False, indent=2))
            return 0
        if not args.results:
            raise ValueError("--results is required unless --dry-run")
        rows = read_jsonl(args.results)
        schemas = read_json(args.suite.parent / suite["tool_schema_snapshot"])["tools"]
        annotations = read_jsonl(args.annotations) if args.annotations else []
        judge = None
        if args.judge == "openai-compatible":
            if not args.judge_base_url or not args.judge_model:
                raise ValueError("judge requires base URL and model (flags or RAGENT_JUDGE_* env)")
            judge = OpenAICompatibleJudge(args.judge_base_url, args.judge_model,
                                          os.environ.get(args.judge_key_env, ""), args.judge_timeout)
        scores, summary = score_dataset(suite, sha256, rows, meta=meta, annotations=annotations,
                                        judge=judge, schemas=schemas, top_ks=args.top_k,
                                        condition=args.condition, run_id=args.run_id, artifact_hashes=artifact_hashes)
        args.output_dir.mkdir(parents=True, exist_ok=True)
        (args.output_dir / "scores.jsonl").write_text("".join(json.dumps(s, ensure_ascii=False) + "\n" for s in scores), encoding="utf-8")
        (args.output_dir / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        (args.output_dir / "report.md").write_text(render_report(scores, summary), encoding="utf-8")
        if args.write_annotation_template:
            planned = selection_scenarios(suite, meta)
            chosen, _ = choose_attempts([r for r in rows if r.get("run_id") == summary["run_id"] and r.get("condition_id") == summary["condition_id"]], planned)
            templates = [annotation_template(s, t, chosen[s["case_id"]][str(t["turn_id"])])
                         for s in planned for t in s["turns"] if str(t["turn_id"]) in chosen[s["case_id"]]]
            args.write_annotation_template.parent.mkdir(parents=True, exist_ok=True)
            args.write_annotation_template.write_text("".join(json.dumps(t, ensure_ascii=False) + "\n" for t in templates), encoding="utf-8")
        print(f"SCORE_OK: {summary['turns']['planned']} planned turns; {summary['turns']['unknown']} unknown; {args.output_dir}")
        return 0
    except (OSError, ValueError, KeyError) as exc:
        print("SCORE_ERROR: " + str(exc))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
