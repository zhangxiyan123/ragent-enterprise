"""Summarize preserved phase journals and externally reviewed, hash-bound scores."""
from __future__ import annotations

import hashlib
import json
import statistics
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / "artifacts/ragent-reliability-20261009"
PHASES = {"base": "基线", "evidence": "A：独立证据身份", "original": "A+B：原问题与改写分离",
          "grounded": "A+B+C：引用校验与语义审核", "tools": "A+B+C+D：工具澄清与能力检查"}


def rows(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8-sig").splitlines() if line.strip()]


def latest(items: list[dict]) -> dict[tuple[str, str], dict]:
    return {(r["case_id"], str(r["turn_id"])): r for r in items}


def milliseconds(items: list[dict], key: str) -> str:
    values = [r[key] / 1000 for r in items if isinstance(r.get(key), (int, float))]
    return f"{statistics.mean(values):.2f} / {statistics.median(values):.2f}" if values else "未记录"


def main() -> None:
    sections = ["# 同模型 RAG 可靠性分阶段实验", "",
                "每个阶段重新开会话，用相同五场景、七次输入完整执行。预留检查集为七场景、十二次输入，来自既有公开开发题库，不是独立隐藏测试。题目及 Gold 没有发送给系统作为上下文，未改题库、索引、配置模型与检索预算。",
                "",
                "通过数采用逐题实际回答、同次证据和固定 Gold 的 Codex 证据审阅，不是独立人类评审或 RAGAS 分数。每阶段只有一次完整执行，多轮回合不独立；表中差异是本轮观察，不是稳定提升率或各模块贡献率。",
                "",
                "Trace 的 SUCCESS 表示执行成功，不表示内容正确。旧 Trace 的改写/意图/生成没有完整输入输出，需要关联同次 Chat 快照；新 C 分支另存两轮请求、响应与结论审核。KB执行集合未捕获的回合，其路由准确率保持 UNKNOWN；runtime_verified=false。",
                "", "## 开发回归集", "",
                "| 阶段 | 执行成功 | 语义通过 | 全场景通过 | 首回答等待：均值/中位数 s | 完整回答：均值/中位数 s |",
                "|---|---:|---:|---:|---:|---:|"]
    data = {}
    for phase, title in PHASES.items():
        folder = OUTPUT / f"{phase}-pilot"
        result_path = folder / "results.jsonl"
        if not result_path.exists():
            continue
        journal = latest(rows(result_path))
        score_path = folder / "scores-reviewed/scores.jsonl"
        score_rows = latest(rows(score_path)) if score_path.exists() else {}
        verdicts = {key: score_rows.get(key, {}).get("semantic", {}).get("status", "未复核") for key in journal}
        scenes = set(key[0] for key in journal)
        scene_passes = sum(all(verdicts[k] == "PASS" for k in journal if k[0] == case) for case in scenes)
        reviewed = len(score_rows) == len(journal)
        semantic = f"{sum(v == 'PASS' for v in verdicts.values())}/{len(journal)}" if reviewed else "未完成复核"
        scene_text = f"{scene_passes}/{len(scenes)}" if reviewed else "未完成复核"
        sections.append(f"| {title} | {sum(r['status'] == 'SUCCESS' for r in journal.values())}/{len(journal)} | {semantic} | {scene_text} | {milliseconds(list(journal.values()), 'ttft_ms')} | {milliseconds(list(journal.values()), 'total_latency_ms')} |")
        data[phase] = {"results_sha256": hashlib.sha256(result_path.read_bytes()).hexdigest(),
                       "rows": journal, "scores": score_rows, "verdicts": verdicts}
    sections += ["", "## 各题语义判定", "", "| 场景/回合 | " + " | ".join(PHASES[p] for p in data) + " |",
                 "|---|" + "---|" * len(data)]
    identities = sorted(set(k for phase in data.values() for k in phase["rows"]))
    for identity in identities:
        sections.append(f"| {identity[0]} T{identity[1]} | " + " | ".join(data[p]["verdicts"].get(identity, "未执行") for p in data) + " |")
    sections += ["", "每个阶段的完整回答、标答、逐项判定在对应目录的 `逐题回答对照.md`；原始回答/实际证据在 `results.jsonl`。首回答等待取客户端首次非空 content 事件，不是 SSE meta、后台生成标题或模型草稿首 token。C 必须等草稿和审核完成才发布内容，因此不属于逐 token 流式分支。", "",
                 "## 预留检查集", "", "| 配置 | 执行成功 | 语义通过 | 全场景通过 | 首回答等待：均值/中位数 s |", "|---|---:|---:|---:|---:|"]
    for phase in ("base", "tools"):
        folder = OUTPUT / f"{phase}-held-out"
        result_path, score_path = folder / "results.jsonl", folder / "scores-reviewed/scores.jsonl"
        if not result_path.exists():
            continue
        journal = latest(rows(result_path))
        score_rows = latest(rows(score_path)) if score_path.exists() else {}
        verdicts = {key: score_rows.get(key, {}).get("semantic", {}).get("status", "未复核") for key in journal}
        scene_ids = set(k[0] for k in journal)
        complete = len(score_rows) == len(journal)
        passing = f"{sum(v == 'PASS' for v in verdicts.values())}/{len(journal)}" if complete else "未完成复核"
        scene_passing = f"{sum(all(verdicts[k] == 'PASS' for k in journal if k[0] == case) for case in scene_ids)}/{len(scene_ids)}" if complete else "未完成复核"
        sections.append(f"| {PHASES[phase]} | {sum(r['status'] == 'SUCCESS' for r in journal.values())}/{len(journal)} | {passing} | {scene_passing} | {milliseconds(list(journal.values()), 'ttft_ms')} |")
    sections += ["", "## 原始结果校验", "", *[f"- {p}-pilot/results.jsonl：SHA256 `{v['results_sha256']}`。" for p, v in data.items()], ""]
    (OUTPUT / "分阶段评测对照.md").write_text("\n".join(sections), encoding="utf-8")
    print(json.dumps({"report": str(OUTPUT / "分阶段评测对照.md"), "phases": list(data)}, ensure_ascii=False))


if __name__ == "__main__":
    main()
