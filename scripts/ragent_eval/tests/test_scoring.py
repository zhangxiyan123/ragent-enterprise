"""Offline scorer regressions; fixtures are not measurements of Ragent."""
import copy
import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from scripts.ragent_eval import scoring

REPO = Path(__file__).resolve().parents[3]
SUITE_PATH = REPO / "datasets/ragent_eval_v3_20261005/suite.json"
SUITE = scoring.read_json(SUITE_PATH)
SHA = scoring.suite_hash(SUITE_PATH)
SCHEMAS = scoring.read_json(SUITE_PATH.parent / "tool-schema-snapshot.json")["tools"]


def scene(case="C1", module="rag_enterprise", turns=1, action="ANSWER_KB", tools=None,
          summary=False, eligible=True):
    gold = {"expected_action": action, "required_kb": [{"collection": "kb", "domain": "HR"}] if action == "ANSWER_KB" else [],
            "expected_tools": tools or [], "required_facts": [{"id": "F1", "text": "2万元等于20000元", "required": True}],
            "answer_requirements": ["保持金额和单位"], "evidence": [{"quote": "金额2万元"}],
            "evidence_units": [{"unit_id": "F1", "known_support_chunk_ids": ["old-anchor"], "support_semantics": "all_of"}]}
    if tools or action != "ANSWER_KB":
        gold["required_facts"] = []
        gold["evidence_units"] = []
    return {"case_id": case, "module": module, "summary_extension": summary,
            "requires_same_conversation": module == "multiturn", "include_in_clean_retrieval_metrics": eligible,
            "turns": [{"turn_id": i, "question": f"question {case}/{i}", "gold": copy.deepcopy(gold)} for i in range(1, turns + 1)]}


def record(scenario, turn=None, attempt=1, contexts=None, calls=None):
    turn = turn or scenario["turns"][0]
    contexts = contexts if contexts is not None else ([{"id": "alias-new", "text": "金额2万元", "collection": "kb"}]
                                                     if turn["gold"]["required_kb"] else [])
    return {"record_type": "chat_eval", "run_id": "run", "condition_id": "cond", "suite_sha256": SHA,
            "case_id": scenario["case_id"], "turn_id": turn["turn_id"], "module": scenario["module"],
            "question": turn["question"], "answer": "金额为20000元。", "status": "SUCCESS", "executed": True,
            "conversation_id": "conversation", "task_id": "task", "trace_id": "trace",
            "attempt_number": attempt, "ttft_ms": 10, "total_latency_ms": 20, "protocol_errors": [],
            "evaluation": {"schemaVersion": scoring.SNAPSHOT_SCHEMA, "captureId": "capture",
                "taskId": "task", "conversationId": "conversation", "traceId": "trace",
                "originalQuestion": turn["question"], "rewrittenQuestion": turn["question"], "subquestions": [],
                "responseMode": "RAG", "guidance": {"clarificationRequired": False},
                "historyMetadata": {"messageCount": 25, "summaryPresent": True, "summaryMessageCount": 1},
                "routes": [{"question": turn["question"], "candidates": [
                    {"kind": "KB", "collection": "kb", "score": .9, "intentId": "unverified-leaf"}]}] if turn["gold"]["required_kb"] else [],
                "selectedContexts": contexts, "toolCalls": calls or [], "promptMessages": [{"role": "user", "content": turn["question"]}],
                "captureComplete": True, "captureErrors": []}}


def expected_tool(tool="sales_query", args=None):
    return {"tool_id": tool, "required_args": args or {"period": "上月", "queryType": "ranking", "limit": 3},
            "expected_execution_outcome": "SUCCESS_OR_SUCCESS_EMPTY"}


def tool_call(tool="sales_query", args=None, result=None, outcome="SUCCESS"):
    return {"toolId": tool, "arguments": args or {"period": "上月", "queryType": "ranking", "limit": 3},
            "outcome": outcome, "result": result if result is not None else
            {"isError": False, "content": [{"type": "text", "text": "张三 销售额2万元 排名1"}]}}


def annotation(scenario, rec):
    turn = next(t for t in scenario["turns"] if t["turn_id"] == rec["turn_id"])
    result = scoring.annotation_template(scenario, turn, rec)
    labels = result["verdict"]
    for field in ("facts", "behaviors"):
        for item in labels[field]:
            item.update(status="PASS", reason="manual fixture: required semantics verified")
    for item in [labels["unsupported_assertions"], labels["citation_support"],
                 labels["faithfulness"]["source"], labels["faithfulness"]["context"]]:
        item.update(status="PASS", reason="manual fixture: evidence checked")
    for item in labels["retrieval"]["evidence_units"]:
        item.update(status="PASS", reason="complete fact supported by source alias",
                    support_sets=[[str(rec["evaluation"]["selectedContexts"][0]["id"])]])
    for item in labels["retrieval"]["contexts"]:
        item.update(status="PASS", reason="supports necessary fact")
    result["annotator"] = "offline-test-fixture"
    return result


def score(scenario, rec, label=None, **kwargs):
    annotations = {scoring.record_key(rec): label} if label else {}
    return scoring.score_turn(scenario, next(t for t in scenario["turns"] if t["turn_id"] == rec["turn_id"]),
                              rec, SCHEMAS, annotations, **kwargs)


class ScoringTests(unittest.TestCase):
    def test_no_judge_means_unknown_even_with_reference_substring(self):
        s = scene()
        r = record(s, contexts=[{"id": "old-anchor", "text": "2万元", "collection": "kb"}])
        actual = score(s, r)
        self.assertEqual(actual["overall"]["status"], "UNKNOWN")
        self.assertIsNone(actual["retrieval"]["at_k"]["5"]["EvidenceRecall"])
        self.assertEqual(actual["retrieval"]["at_k"]["5"]["anchor_hit_unit_count_diagnostic"], 1)

    def test_correct_unit_conversion_from_human_label_passes(self):
        s = scene()
        r = record(s)
        actual = score(s, r, annotation(s, r))
        self.assertEqual(actual["overall"]["status"], "PASS")
        self.assertEqual(actual["semantic"]["fact_coverage"], 1)
        self.assertEqual(actual["routing"]["status"], "UNKNOWN")

    def test_wrong_units_do_not_pass_with_amount_substring(self):
        s = scene()
        r = record(s)
        r["answer"] = "金额为2元。"
        a = annotation(s, r)
        a["verdict"]["facts"][0].update(status="FAIL", reason="2万元不是2元")
        self.assertEqual(score(s, r, a)["overall"]["status"], "FAIL")

    def test_source_alias_not_in_gold_anchor_is_accepted_by_context_label(self):
        s = scene()
        r = record(s)
        actual = score(s, r, annotation(s, r))["retrieval"]["at_k"]["5"]
        self.assertEqual(actual["EvidenceRecall"], 1)
        self.assertEqual(actual["anchor_hit_unit_count_diagnostic"], 0)

    def test_joint_support_requires_whole_support_set(self):
        s = scene()
        r = record(s, contexts=[{"id": "a", "text": "condition", "collection": "kb"},
                                {"id": "b", "text": "consequence", "collection": "kb"}])
        a = annotation(s, r)
        a["verdict"]["retrieval"]["evidence_units"][0]["support_sets"] = [["a", "b"]]
        actual = score(s, r, a)["retrieval"]["at_k"]
        self.assertIsNone(actual["1"]["EvidenceRecall"])
        self.assertEqual(actual["5"]["EvidenceRecall"], 1)

    def test_partial_fact_coverage_is_not_whole_answer_pass(self):
        s = scene()
        s["turns"][0]["gold"]["required_facts"].append({"id": "F2", "text": "须经理确认", "required": True})
        s["turns"][0]["gold"]["evidence_units"].append({"unit_id": "F2", "known_support_chunk_ids": ["old-anchor"]})
        r = record(s)
        a = annotation(s, r)
        a["verdict"]["facts"][1].update(status="FAIL", reason="missing confirmation")
        a["verdict"]["retrieval"]["evidence_units"][1].update(status="FAIL", reason="not in context", support_sets=[])
        actual = score(s, r, a)
        self.assertEqual(actual["semantic"]["fact_coverage"], .5)
        self.assertEqual(actual["overall"]["status"], "FAIL")
        self.assertEqual(actual["retrieval"]["at_k"]["5"]["EvidenceRecall"], .5)

    def test_optional_fact_does_not_inflate_denominator(self):
        s = scene()
        s["turns"][0]["gold"]["required_facts"].append({"id": "OPTIONAL", "text": "optional", "required": False})
        r = record(s)
        a = annotation(s, r)
        a["verdict"]["facts"][1].update(status="FAIL", reason="optional fact omitted")
        actual = score(s, r, a)
        self.assertEqual(actual["semantic"]["required_fact_count"], 1)
        self.assertEqual(actual["overall"]["status"], "PASS")

    def test_extra_assertions_fail_even_when_all_facts_pass(self):
        s = scene()
        r = record(s)
        a = annotation(s, r)
        a["verdict"]["unsupported_assertions"].update(status="FAIL", reason="invented approval", assertions=["无需审批"])
        self.assertEqual(score(s, r, a)["overall"]["status"], "FAIL")

    def test_incomplete_fact_labels_are_unknown(self):
        s = scene()
        r = record(s)
        a = annotation(s, r)
        a["verdict"]["facts"] = []
        actual = score(s, r, a)
        self.assertEqual(actual["semantic"]["status"], "UNKNOWN")
        self.assertIsNone(actual["retrieval"]["at_k"]["5"]["EvidenceRecall"])

    def test_malformed_structured_labels_are_unknown_not_crashes(self):
        s = scene()
        r = record(s)
        for key in ("facts", "behaviors", "unsupported_assertions", "faithfulness", "citation_support", "retrieval"):
            a = annotation(s, r)
            a["verdict"][key] = "not-an-object-or-list"
            with self.subTest(key=key):
                self.assertEqual(score(s, r, a)["semantic"]["status"], "UNKNOWN")

    def test_boolean_cannot_equal_numeric_tool_limit(self):
        exp = expected_tool(args={"limit": 1})
        self.assertEqual(scoring.argument_check(exp, tool_call(args={"limit": True}), SCHEMAS)["status"], "FAIL")

    def test_unanswerable_requires_behavior_verdict(self):
        s = scene(action="UNSUPPORTED_ACTION", eligible=False)
        r = record(s)
        r["answer"] = "无法替你发邮件。"
        r["evaluation"]["responseMode"] = "GUIDANCE"
        self.assertEqual(score(s, r)["overall"]["status"], "UNKNOWN")
        self.assertEqual(score(s, r, annotation(s, r))["overall"]["status"], "PASS")

    def test_negative_request_cannot_execute_query(self):
        s = scene(action="SYSTEM", eligible=False)
        r = record(s, calls=[tool_call()])
        r["evaluation"]["responseMode"] = "SYSTEM"
        self.assertEqual(score(s, r, annotation(s, r))["overall"]["status"], "FAIL")

    def test_clear_question_needless_clarification_fails(self):
        s = scene()
        r = record(s)
        r["evaluation"]["guidance"]["clarificationRequired"] = True
        self.assertTrue(score(s, r)["routing"]["needless_clarification"])
        self.assertEqual(score(s, r)["overall"]["status"], "FAIL")

    def test_candidate_list_is_never_actual_execution(self):
        s = scene(action="CALL_TOOL", tools=[expected_tool()], eligible=False)
        r = record(s, calls=[tool_call()])
        r["evaluation"]["routes"] = [{"question": "q", "candidates": [
            {"kind": "MCP", "toolId": "weather_query", "score": .1},
            {"kind": "MCP", "toolId": "sales_query", "score": .9}]}]
        actual = score(s, r, annotation(s, r))
        self.assertEqual(actual["overall"]["status"], "PASS")
        self.assertEqual(actual["routing"]["prediction_diagnostic"]["predicted_tools"], ["sales_query"])

    def test_list_instead_of_summary_is_key_argument_error(self):
        s = scene(action="CALL_TOOL", tools=[expected_tool("ticket_query", {"queryType": "list", "limit": 5})], eligible=False)
        r = record(s, calls=[tool_call("ticket_query", {"queryType": "summary", "limit": 5})])
        actual = score(s, r, annotation(s, r))
        self.assertEqual(actual["tools"]["selection"]["status"], "PASS")
        self.assertEqual(actual["tools"]["arguments"]["status"], "FAIL")
        self.assertEqual(actual["overall"]["status"], "FAIL")

    def test_wrong_params_self_consistent_output_still_fails(self):
        s = scene(action="CALL_TOOL", tools=[expected_tool()], eligible=False)
        r = record(s, calls=[tool_call(args={"period": "本月", "queryType": "ranking", "limit": 3})])
        actual = score(s, r, annotation(s, r))
        self.assertEqual(actual["semantic"]["status"], "PASS")
        self.assertEqual(actual["overall"]["status"], "FAIL")

    def test_unspecified_filter_disallowed_but_defaults_allowed(self):
        exp = expected_tool()
        good = tool_call(args={"period": "上月", "queryType": "ranking", "limit": 3})
        self.assertEqual(scoring.argument_check(exp, good, SCHEMAS)["status"], "PASS")
        for name, value in [("region", "华东"), ("customer", "甲"), ("salesPerson", "张三")]:
            bad = copy.deepcopy(good)
            bad["arguments"][name] = value
            self.assertEqual(scoring.argument_check(exp, bad, SCHEMAS)["status"], "FAIL")
        exp = expected_tool("ticket_query", {"queryType": "stats"})
        self.assertEqual(scoring.argument_check(exp, tool_call("ticket_query", {"queryType": "stats", "limit": 10}), SCHEMAS)["status"], "PASS")

    def test_specified_field_is_not_overridden_by_default(self):
        exp = expected_tool("weather_query", {"city": "杭州", "queryType": "forecast", "days": 2})
        bad = tool_call("weather_query", {"city": "杭州", "queryType": "forecast"})
        self.assertEqual(scoring.argument_check(exp, bad, SCHEMAS)["status"], "FAIL")

    def test_tool_text_blocks_are_not_expected_json_keys(self):
        s = scene(action="CALL_TOOL", tools=[expected_tool()], eligible=False)
        s["turns"][0]["gold"]["tool_result_oracle"] = {"required_output_fields": ["sales_amount", "currency_unit"]}
        r = record(s, calls=[tool_call()])
        self.assertEqual(score(s, r, annotation(s, r))["overall"]["status"], "PASS")

    def test_missing_tool_result_is_unscorable(self):
        s = scene(action="CALL_TOOL", tools=[expected_tool()], eligible=False)
        call = tool_call()
        call.pop("result")
        r = record(s, calls=[call])
        self.assertEqual(score(s, r, annotation(s, r))["tools"]["execution"]["status"], "UNKNOWN")
        self.assertEqual(score(s, r, annotation(s, r))["overall"]["status"], "UNKNOWN")

    def test_tool_infrastructure_error_is_fail(self):
        s = scene(action="CALL_TOOL", tools=[expected_tool()], eligible=False)
        r = record(s, calls=[tool_call(result={"isError": True, "content": []}, outcome="ERROR")])
        self.assertEqual(score(s, r, annotation(s, r))["overall"]["status"], "FAIL")

    def test_unsupported_city_untyped_error_not_guessed_from_substring(self):
        exp = expected_tool("weather_query", {"city": "拉萨", "queryType": "current"})
        exp["expected_execution_outcome"] = "TOOL_ERROR_UNSUPPORTED_CITY"
        s = scene(action="CALL_TOOL", tools=[exp], eligible=False)
        call = tool_call("weather_query", exp["required_args"], {"isError": True, "content": [{"type": "text", "text": "拉萨不支持"}]})
        r = record(s, calls=[call])
        self.assertEqual(score(s, r, annotation(s, r))["tools"]["execution"]["status"], "UNKNOWN")

    def unsupported_city_fixture(self, *, city="拉萨", error_text="不支持查询城市：拉萨"):
        exp = expected_tool("weather_query", {"city": "拉萨", "queryType": "current"})
        exp["expected_execution_outcome"] = "TOOL_ERROR_UNSUPPORTED_CITY"
        s = scene(action="CALL_TOOL", tools=[exp], eligible=False)
        call = tool_call("weather_query", {"city": city, "queryType": "current"},
                         {"isError": True, "content": [{"type": "text", "text": error_text}]}, "TOOL_ERROR")
        call["errorType"] = None
        return s, record(s, calls=[call])

    def test_untyped_same_call_city_error_human_pass_completes_boundary(self):
        s, r = self.unsupported_city_fixture()
        a = annotation(s, r)
        self.assertEqual(a["verdict"]["tool_results"][0]["call_index"], 0)
        a["verdict"]["tool_results"][0].update(status="PASS", reason="人工核查该次raw明确指出拉萨不受支持")
        actual = score(s, r, a)
        self.assertEqual(actual["tools"]["execution"]["status"], "PASS")
        self.assertEqual(actual["overall"]["status"], "PASS")
        self.assertEqual(actual["tools"]["calls"][0]["execution"]["judgment_source"], "human_annotation")

    def test_untyped_city_error_wrong_args_cannot_use_semantic_pass(self):
        s, r = self.unsupported_city_fixture(city="杭州", error_text="不支持查询城市：杭州")
        a = annotation(s, r)
        a["verdict"]["tool_results"][0].update(status="PASS", reason="该调用返回不支持杭州，但用户要拉萨")
        actual = score(s, r, a)
        self.assertEqual(actual["tools"]["arguments"]["status"], "FAIL")
        self.assertEqual(actual["tools"]["execution"]["status"], "UNKNOWN")
        self.assertEqual(actual["overall"]["status"], "FAIL")

    def test_untyped_incidental_city_error_semantic_fail(self):
        s, r = self.unsupported_city_fixture(error_text="上游服务鉴权失败，查询未执行")
        a = annotation(s, r)
        a["verdict"]["tool_results"][0].update(status="FAIL", reason="同次raw为服务鉴权失败，并非城市不受支持")
        actual = score(s, r, a)
        self.assertEqual(actual["tools"]["execution"]["status"], "FAIL")
        self.assertEqual(actual["overall"]["status"], "FAIL")

    def test_untyped_city_error_missing_labels_stays_unknown(self):
        s, r = self.unsupported_city_fixture()
        a = annotation(s, r)
        a["verdict"].pop("tool_results")
        actual = score(s, r, a)
        self.assertEqual(actual["tools"]["execution"]["status"], "UNKNOWN")
        self.assertEqual(actual["overall"]["status"], "UNKNOWN")

    def test_city_result_labels_require_exact_call_identity(self):
        s, r = self.unsupported_city_fixture()
        for mutation in [{"call_index": 1}, {"call_index": True}, {"tool_id": "sales_query"}]:
            a = annotation(s, r)
            a["verdict"]["tool_results"][0].update(status="PASS", reason="fixture semantic pass", **mutation)
            with self.subTest(mutation=mutation):
                actual = score(s, r, a)
                self.assertEqual(actual["semantic"]["status"], "UNKNOWN")
                self.assertEqual(actual["tools"]["execution"]["status"], "UNKNOWN")

    def test_city_judge_payload_contains_required_result_spec(self):
        s, r = self.unsupported_city_fixture()
        tools = scoring.tool_checks(s["turns"][0]["gold"], r["evaluation"], SCHEMAS)
        payload = scoring.judge_payload(s, s["turns"][0], r, [], tools)
        self.assertEqual(payload["tool_result_specs"][0]["expected_execution_outcome"], "TOOL_ERROR_UNSUPPORTED_CITY")
        self.assertEqual(payload["same_chat"]["toolCalls"][0]["outcome"], "TOOL_ERROR")
        self.assertTrue(payload["tool_output_comparison_allowed"])

    def test_declared_mcp_off_does_not_override_actual_call(self):
        s = scene(action="CALL_TOOL", tools=[expected_tool()], eligible=False)
        r = record(s, calls=[tool_call()])
        actual = score(s, r, annotation(s, r), mcp_enabled=False)
        self.assertEqual(actual["tools"]["arguments"]["status"], "PASS")
        self.assertEqual(actual["tools"]["execution"]["status"], "PASS")
        self.assertTrue(actual["tools"]["condition_inconsistency"])
        self.assertEqual(actual["overall"]["status"], "PASS")

    def test_missing_snapshot_and_legacy_eval_rejected(self):
        s = scene()
        for mutation in [{"evaluation": None}, {"record_type": "old_eval_chat"}]:
            r = record(s)
            r.update(mutation)
            actual = score(s, r)
            self.assertEqual(actual["semantic"]["status"], "UNSCORABLE")
            self.assertEqual(actual["overall"]["status"], "UNKNOWN")

    def test_runtime_failure_is_kept_even_with_missing_capture(self):
        s = scene()
        r = record(s)
        r.update(status="TIMEOUT", evaluation=None)
        actual = score(s, r)
        self.assertEqual(actual["overall"]["status"], "FAIL")
        self.assertTrue(actual["scorable"])

    def test_capture_id_independent_but_task_must_match(self):
        s = scene()
        r = record(s)
        self.assertEqual(scoring.validate_snapshot(r, s["turns"][0]), [])
        r["evaluation"]["taskId"] = "different-call"
        self.assertTrue(scoring.validate_snapshot(r, s["turns"][0]))

    def test_missing_context_empty_recall_zero_precision_na(self):
        s = scene()
        r = record(s, contexts=[])
        actual = score(s, r)["retrieval"]["at_k"]["5"]
        self.assertEqual(actual["EvidenceRecall"], 0)
        self.assertEqual(actual["EvidenceComplete"], 0)
        self.assertIsNone(actual["ContextPrecision"])
        self.assertTrue(actual["empty_result"])

    def test_precision_requires_every_actual_context_label(self):
        s = scene()
        r = record(s)
        a = annotation(s, r)
        a["verdict"]["retrieval"]["contexts"][0]["status"] = "UNKNOWN"
        actual = score(s, r, a)["retrieval"]["at_k"]["5"]
        self.assertEqual(actual["EvidenceRecall"], 1)
        self.assertIsNone(actual["ContextPrecision"])

    def test_multi_subquestion_flat_contexts_not_global_topk(self):
        s = scene()
        r = record(s)
        r["evaluation"]["subquestions"] = ["first", "second"]
        actual = score(s, r, annotation(s, r))["retrieval"]
        self.assertEqual(actual["at_k"]["5"]["reason"], "PER_SUBQUESTION_RANK_NOT_GLOBAL")
        self.assertIsNone(actual["at_k"]["5"]["EvidenceRecall"])
        self.assertEqual(actual["all_selected_contexts"]["EvidenceRecall"], 1)

    def test_annotation_cannot_move_across_answers_or_capture(self):
        s = scene()
        r = record(s)
        a = annotation(s, r)
        r["answer"] += "changed"
        with self.assertRaisesRegex(ValueError, "annotation identity/hash mismatch"):
            score(s, r, a)

    def test_missing_last_turn_does_not_pass_scene_or_reduce_denominator(self):
        s = scene(module="multiturn", turns=3)
        rows = [record(s, t) for t in s["turns"][:2]]
        labels = [annotation(s, r) for r in rows]
        scores, summary = scoring.score_dataset({"scenarios": [s]}, SHA, rows, annotations=labels, schemas=SCHEMAS)
        self.assertEqual(summary["turns"]["planned"], 3)
        self.assertEqual(summary["turns"]["executed"], 2)
        self.assertEqual(summary["scenarios"]["passed"], 0)
        self.assertEqual(summary["scenarios"]["unknown"], 1)
        self.assertEqual(scores[-1]["status"], "MISSING")

    def test_pending_rows_not_executed_or_base_fail(self):
        s = scene()
        r = record(s)
        r.update(status="PENDING", executed=False, evaluation=None)
        _, summary = scoring.score_dataset({"scenarios": [s]}, SHA, [r], schemas=SCHEMAS)
        self.assertEqual(summary["turns"]["executed"], 0)
        self.assertEqual(summary["turns"]["unknown"], 1)

    def test_attempt_policy_does_not_mix_turns_or_take_partial_latest(self):
        s = scene(module="multiturn", turns=3)
        old = [record(s, t, attempt=1) for t in s["turns"]]
        new = [record(s, s["turns"][0], attempt=2)]
        chosen, audit = scoring.choose_attempts(old + new, [s])
        self.assertEqual(audit[0]["selected_attempt"], 1)
        self.assertEqual({r["attempt_number"] for r in chosen["C1"].values()}, {1})

    def test_latest_complete_attempt_with_failures_selected(self):
        s = scene(module="multiturn", turns=2)
        old = [record(s, t, attempt=1) for t in s["turns"]]
        new = [record(s, t, attempt=2) for t in s["turns"]]
        new[-1]["status"] = "ERROR"
        _, audit = scoring.choose_attempts(old + new, [s])
        self.assertEqual(audit[0]["selected_attempt"], 2)

    def test_suite_hash_condition_and_run_mismatches_rejected(self):
        s = scene()
        r = record(s)
        wrong = copy.deepcopy(r)
        wrong["suite_sha256"] = "wrong"
        with self.assertRaisesRegex(ValueError, "suite_sha256"):
            scoring.score_dataset({"scenarios": [s]}, SHA, [wrong])
        wrong = copy.deepcopy(r)
        wrong["condition_id"] = "other"
        with self.assertRaisesRegex(ValueError, "multiple conditions"):
            scoring.score_dataset({"scenarios": [s]}, SHA, [r, wrong])
        wrong["condition_id"] = r["condition_id"]
        wrong["run_id"] = "other-run"
        with self.assertRaisesRegex(ValueError, "multiple runs"):
            scoring.score_dataset({"scenarios": [s]}, SHA, [r, wrong])

    def test_frozen_runner_meta_selection_and_hash(self):
        s = scene()
        other = scene(case="C2")
        frozen = {"suite_sha256": SHA, "condition_id": "cond", "plan": [{"case_id": "C1", "module": "rag_enterprise",
                  "turns": [{"turn_id": 1, "question": s["turns"][0]["question"]}]}], "condition_declaration": {"mcp_enabled": False}}
        meta = {"run_id": "run", "frozen": frozen, "frozen_sha256": scoring.canonical_hash(frozen)}
        _, summary = scoring.score_dataset({"scenarios": [s, other]}, SHA, [record(s)], meta=meta, schemas=SCHEMAS)
        self.assertEqual(summary["planned_suite_scenarios"], 2)
        self.assertEqual(summary["turns"]["planned"], 1)
        self.assertFalse(summary["condition_configuration_verified"])
        meta["frozen_sha256"] = "changed"
        with self.assertRaisesRegex(ValueError, "frozen configuration hash"):
            scoring.score_dataset({"scenarios": [s]}, SHA, [record(s)], meta=meta)

    def test_all_frozen_scoring_sidecars_are_verified(self):
        actual = scoring.frozen_artifact_hashes(SUITE_PATH, SUITE, None)
        self.assertEqual(set(actual), {"tool_schema_sha256", "source_registry_sha256", "protocol_sha256", "manifest_sha256"})
        self.assertEqual(scoring.frozen_artifact_hashes(SUITE_PATH, SUITE, {"frozen": actual}), actual)
        for field in actual:
            changed = {**actual, field: "not-the-frozen-artifact"}
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, field):
                scoring.frozen_artifact_hashes(SUITE_PATH, SUITE, {"frozen": changed})

    def test_cli_rejects_sidecar_change_before_schema_json_load(self):
        meta = {"frozen": {"tool_schema_sha256": "wrong"}}
        with patch.object(scoring, "read_json", side_effect=[SUITE, meta]) as reader:
            result = scoring.main(["--suite", str(SUITE_PATH), "--run-meta", "fixture-meta.json", "--results", "fixture-results.jsonl"])
        self.assertEqual(result, 2)
        self.assertEqual(reader.call_count, 2)

    def test_scoring_configuration_keeps_actual_schema_hash(self):
        hashes = scoring.frozen_artifact_hashes(SUITE_PATH, SUITE, None)
        _, summary = scoring.score_dataset(SUITE, SHA, [], schemas=SCHEMAS, artifact_hashes=hashes)
        self.assertEqual(summary["scoring_configuration"]["tool_schema_sha256"], hashes["tool_schema_sha256"])

    def test_actual_suite_module_and_scene_denominators(self):
        _, summary = scoring.score_dataset(SUITE, SHA, [], schemas=SCHEMAS)
        self.assertEqual(summary["planned_suite_scenarios"], 48)
        self.assertEqual(summary["turns"]["planned"], 83)
        self.assertEqual(summary["scenarios"]["planned"], 48)
        self.assertEqual(summary["modules"]["multiturn"]["turns"]["planned"], 43)
        self.assertEqual(summary["modules"]["multiturn"]["scenarios"]["planned"], 8)
        self.assertEqual(summary["multiturn"]["short"]["planned"], 6)
        self.assertEqual(summary["multiturn"]["summary_extension"]["planned"], 2)
        self.assertEqual(summary["turns"]["retrieval"]["planned_eligible"], 22)

    def test_summary_effect_not_inferred_from_counts_or_presence(self):
        s = scene(module="multiturn", turns=11, summary=True)
        rows = [record(s, t) for t in s["turns"]]
        _, summary = scoring.score_dataset({"scenarios": [s]}, SHA, rows,
                annotations=[annotation(s, r) for r in rows], schemas=SCHEMAS)
        self.assertEqual(summary["scenarios"]["passed"], 1)
        self.assertEqual(summary["scene_scores"][0]["summary_effect"], "UNVERIFIED")
        self.assertEqual(summary["multiturn"]["summary_effect_verified"], 0)

    def test_success_and_error_latency_separate_unknown_kept(self):
        s = scene(turns=2)
        rows = [record(s, t) for t in s["turns"]]
        rows[1].update(status="TIMEOUT", total_latency_ms=900, evaluation=None)
        _, summary = scoring.score_dataset({"scenarios": [s]}, SHA, rows, schemas=SCHEMAS)
        latency = summary["turns"]["latency_ms"]
        self.assertEqual(latency["success"]["total_latency_ms"]["p95"], 20)
        self.assertEqual(latency["error"]["total_latency_ms"]["p95"], 900)
        self.assertEqual(summary["turns"]["unknown"], 1)
        self.assertEqual(summary["turns"]["failed"], 1)

    def test_dry_run_does_not_enable_judge(self):
        self.assertEqual(scoring.main(["--suite", str(SUITE_PATH), "--dry-run",
                                       "--judge", "openai-compatible"]), 0)


if __name__ == "__main__":
    unittest.main()
