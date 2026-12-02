"""Freeze and execute one declared, independently switchable reliability phase.

Service launch/restart is deliberately separate. This script never changes model
settings, corpus, Gold or service configuration. It generates experiment records
and invokes the same-Chat runner using environment credentials.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / "artifacts/ragent-reliability-20261009"
PILOT = ["RAG-E02", "RAG-B02", "TOOL01", "ROUTE06", "MULTI02"]
HELD_OUT = ["RAG-B05", "RAG-B06", "RAG-B09", "RAG-E03", "TOOL02", "MULTI03", "MULTI05"]
PHASES = {"base": (False, False, False, False), "evidence": (True, False, False, False),
          "original": (True, True, False, False), "grounded": (True, True, True, False),
          "tools": (True, True, True, True)}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=PHASES)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--pid", type=int, required=True)
    parser.add_argument("--held-out", action="store_true")
    parser.add_argument("--prepare-only", action="store_true")
    args = parser.parse_args()
    flags = dict(zip(("evidence-identity", "original-question", "grounded-answer", "tool-guidance"), PHASES[args.phase], strict=True))
    name = args.phase + ("-held-out" if args.held_out else "-pilot")
    output = OUTPUT / name
    output.mkdir(parents=True, exist_ok=True)
    runtime = json.loads((ROOT / "artifacts/ragent-eval-live-20261009/runtime-current.json").read_text(encoding="utf-8-sig"))
    runtime["purpose"] = "single-phase-reliability-experiment"
    runtime["backend"]["pid"] = args.pid
    runtime["backend"]["jar_sha256"] = hashlib.sha256(args.jar.read_bytes()).hexdigest()
    runtime["reliability_flags"] = flags
    runtime["backend"]["launch_overrides"]["rag.reliability"] = flags
    runtime["experiment"] = {"phase": args.phase, "unit": "scenario", "within_scenario_turns_not_independent": True,
                             "held_out": args.held_out, "baseline_output": "../base-pilot/results.jsonl",
                             "corpus_model_and_retrieval_settings_unchanged": True,
                             "source_hashes": {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest()
                                               for p in ROOT.glob("bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/prompt/*.java")}}
    condition = {"condition_id": "reliability-" + name + "-20261009", "mcp_enabled": True,
                 "vector_enabled": True, "bm25_enabled": True, "rerank_enabled": True,
                 "reliability_flags": flags, "comparison": "current_model_frozen_gold_cumulative_single_phase"}
    runtime_path = output / "runtime.json"
    condition_path = output / "condition.json"
    for path, value in ((runtime_path, runtime), (condition_path, condition)):
        encoded = json.dumps(value, ensure_ascii=False, indent=2) + "\n"
        if path.exists() and path.read_text(encoding="utf-8") != encoded:
            raise ValueError("Refuse to change previously frozen phase metadata: " + str(path))
        path.write_text(encoded, encoding="utf-8")
    if args.prepare_only:
        print(json.dumps({"phase": name, "flags": flags, "output": str(output)}, ensure_ascii=False))
        return
    cmd = [sys.executable, "-m", "scripts.ragent_eval.runner", "--condition-id", condition["condition_id"],
           "--cases", *(HELD_OUT if args.held_out else PILOT), "--runtime-manifest", str(runtime_path),
           "--condition-config", str(condition_path), "--output-dir", str(output), "--timeout", "300"]
    raise SystemExit(subprocess.call(cmd, cwd=ROOT))


if __name__ == "__main__":
    main()
