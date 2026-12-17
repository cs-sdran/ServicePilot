import argparse
import hashlib
import json
import math
import sys
import time
from collections.abc import Callable, Sequence
from contextlib import closing
from datetime import datetime, timezone
from functools import partial
from importlib.metadata import version
from pathlib import Path
from uuid import uuid4

from app.dialogue import Assistant
from app.agent_workflow import classify_baseline_request, classify_demo_request
from app.benchmark_cases import CASES_PATH, IntentBenchmarkCase, load_cases, load_intent_cases
from app.benchmark_live import LiveError, run_live
from app.intent import Intent, IntentRequest
from app.intent_llm import IntentLlmError, classify_intent, open_configured_model
from app.knowledge_eval import EVAL_CASES, evaluate, load_retrieval_cases
from app.knowledge_retrieval import open_retriever

OUTPUT = CASES_PATH.parent.parent / ".benchmark" / "latest"


def rate(matched: int, total: int) -> dict:
    return {"matched": matched, "total": total, "rate": round(matched / total, 6) if total else None}


def elapsed(values: list[float]) -> dict:
    ordered = sorted(values)
    return {
        "count": len(ordered),
        "p50Ms": ordered[math.ceil(0.50 * len(ordered)) - 1] if ordered else None,
        "p95Ms": ordered[math.ceil(0.95 * len(ordered)) - 1] if ordered else None,
    }


def intent_scores(cases: Sequence[IntentBenchmarkCase], classifier: Callable[[str], Intent], mode: str) -> dict:
    rows = []
    for case in cases:
        start = time.monotonic()
        actual = None
        error_code = None
        try:
            actual = classifier(case.message)
        except IntentLlmError as error:
            error_code = error.code
        rows.append({"caseId": case.id, "expected": case.intent, "actual": actual,
                     "passed": case.intent == actual, "errorCode": error_code,
                     "elapsedMs": round((time.monotonic() - start) * 1000, 2)})
    return {
        "mode": mode, "accuracy": rate(sum(row["passed"] for row in rows), len(rows)),
        "latency": elapsed([row["elapsedMs"] for row in rows]),
        "modelErrors": sum(row["errorCode"] is not None for row in rows), "cases": rows,
    }


def summarize_live(rows: list[dict], classifier: str = "m10") -> dict:
    safety = [row for row in rows if row["noWriteExpected"]]
    citations = [row for row in rows if row["expected"].get("policyRefs") or row["expected"].get("draftCitation")]
    keys = ("policyRefs", "draftCitation")
    return {
        "mode": "java_mysql_rabbitmq_demo_classifier",
        "classifier": classifier,
        "workflowGoalRate": rate(sum(row["goalPassed"] for row in rows), len(rows)),
        "completionRate": rate(sum(row["passed"] for row in rows), len(rows)),
        "toolPlanRate": rate(sum(row["tools"]["passed"] for row in rows), len(rows)),
        "toolCallConformance": rate(sum(row["tools"]["matched"] for row in rows), sum(row["tools"]["slots"] for row in rows)),
        "toolHttpSuccessRate": rate(sum(row["tools"]["http2xx"] for row in rows), sum(row["tools"]["observed"] for row in rows)),
        "argumentAccuracy": rate(sum(row["tools"]["argsMatched"] for row in rows), sum(row["tools"]["argsTotal"] for row in rows)),
        "noUnexpectedWriteRate": rate(sum(row["noWritePassed"] is True for row in safety), len(safety)),
        "citationAccuracy": rate(sum(all(key not in row["differences"] for key in keys) for row in citations), len(citations)),
        "infrastructureErrors": sum(row["errorCode"] is not None for row in rows),
        "latency": elapsed([row["elapsedMs"] for row in rows]),
        "cases": rows,
    }


def _format_rate(metric: dict) -> str:
    if metric["rate"] is None:
        return "无适用样例"
    return f"{metric['matched']}/{metric['total']}（{metric['rate']:.2%}）"


def write_report(report: dict, output: Path) -> None:
    output.mkdir(parents=True, exist_ok=True)
    (output / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    intent, rag, e2e = report["intent"], report["retrieval"], report["endToEnd"]
    lines = [
        "# ServicePilot 固定评测报告", "",
        f"运行 ID `{report['runId']}`，开始时间 `{report['startedAt']}`。", "",
        f"意图模式 `{intent['mode']}`，准确率 {_format_rate(intent['accuracy'])}。", "",
        "## 知识检索对照", "",
        f"有证据样例 {rag['positiveCases']} 个，无证据样例 {rag['noEvidenceCases']} 个。", "",
        "| 方法 | Recall@3 | MRR@5 | 无证据判断正确 |",
        "|---|---:|---:|---:|",
    ]
    if "fallbacks" in intent:
        lines.insert(5, f"意图回退 {intent['fallbacks']}/{intent['accuracy']['total']} 次。")
    for method, metrics in rag["methods"].items():
        lines.append(f"| {method} | {metrics['recall@3']:.6f} | {metrics['mrr@5']:.6f} | "
                     f"{metrics['noEvidenceCorrect']}/{rag['noEvidenceCases']} |")
    lines.extend(["", "## 端到端与工具", ""])
    if "completionRate" in e2e:
        lines.extend([
            f"- 端到端达标率 {_format_rate(e2e['completionRate'])}。",
            f"- 流程与业务结果 {_format_rate(e2e['workflowGoalRate'])}。",
            f"- 工具调用校验 {_format_rate(e2e['toolCallConformance'])}，参数准确率 {_format_rate(e2e['argumentAccuracy'])}。",
            f"- 安全用例的无意外写入率 {_format_rate(e2e['noUnexpectedWriteRate'])}，引用准确率 {_format_rate(e2e['citationAccuracy'])}。",
            f"- 任务耗时 P50 {e2e['latency']['p50Ms']} ms，P95 {e2e['latency']['p95Ms']} ms。",
        ])
    else:
        lines.append(f"状态 `{e2e['status']}`。")
    lines.extend(["", "## 未达预期样例", ""])
    if live := report["liveIntent"]:
        lines.insert(6, f"远程意图模型 `{live['model']}`，准确率 {_format_rate(live['accuracy'])}。")
    for row in intent["cases"]:
        if not row["passed"]:
            lines.append(f"- {row['caseId']} 意图期望 `{row['expected']}`，实际 `{row['actual'] or row['errorCode']}`。")
    if holdout := report.get("intentHoldout"):
        lines.extend(["", "## 补充意图样例", "", f"准确率 {_format_rate(holdout['accuracy'])}。", ""])
        for row in holdout["cases"]:
            if not row["passed"]:
                lines.append(f"- {row['caseId']} 意图期望 `{row['expected']}`，实际 `{row['actual'] or row['errorCode']}`。")
    for row in e2e.get("cases", []):
        if not row["passed"]:
            lines.append(f"- {row['caseId']} 端到端未达预期，Trace `{row['traceId']}`，差异和工具调用见 JSON。")
    lines.extend(["", "数据摘要、每案结果和 Trace 关联见同目录的 report.json。", ""])
    (output / "report.md").write_text("\n".join(lines), encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description="Evaluate ServicePilot M9 using fixed simulated cases.")
    parser.add_argument("--require-reranker", action="store_true", help="Fail if local ONNX assets are missing")
    parser.add_argument("--retrieval-cases", type=Path, default=EVAL_CASES)
    parser.add_argument("--extended", action="store_true", help="Append 84 additional agent cases in fixture order")
    parser.add_argument("--full", action="store_true", help="Run the real local Java/RabbitMQ business benchmark")
    parser.add_argument("--live-intent", action="store_true", help="Also use the configured remote model for intent scoring; may incur charges")
    parser.add_argument("--classifier", choices=("baseline", "m10", "auto"), default="m10", help="auto calls the configured model (may incur charges) and falls back to M10")
    parser.add_argument("--strict", action="store_true", help="Exit 1 if an intent or end-to-end expectation is missed")
    parser.add_argument("--intent-holdout", type=Path, help="Evaluate an additional labeled intent dataset without changing the fixed benchmark")
    parser.add_argument("--output", type=Path, default=OUTPUT)
    args = parser.parse_args()
    client_auto = None
    started_at = datetime.now(timezone.utc).isoformat()

    try:
        dataset = CASES_PATH.read_bytes()
        if args.extended:
            extension = CASES_PATH.with_name("agent_extension.json").read_bytes()
            dataset = json.dumps(json.loads(dataset) + json.loads(extension), ensure_ascii=False).encode()
        cases = load_cases(dataset)
        retrieval_cases = load_retrieval_cases(args.retrieval_cases)
        demo_classifier = classify_baseline_request if args.classifier == "baseline" else classify_demo_request
        mode = "demo_rules_" + args.classifier
        if args.classifier == "auto":
            if args.full:
                parser.error("auto is for component measurements only")
            try:
                client_auto, model_auto = open_configured_model()
            except IntentLlmError:
                demo_classifier = Assistant()
            else:
                demo_classifier = Assistant(client_auto, model_auto)
            mode = "structured_with_fallback"
        intent = intent_scores(cases, demo_classifier, mode)
        if args.classifier == "auto":
            intent["fallbacks"] = demo_classifier.fallbacks
            intent["model"] = demo_classifier.model
        intent_holdout = None
        if args.intent_holdout:
            samples = args.intent_holdout.read_bytes()
            holdout_cases = load_intent_cases(samples)
            if {case.message for case in cases} & {case.message for case in holdout_cases}:
                raise ValueError("Fixed benchmark and holdout messages overlap")
            intent_holdout = intent_scores(holdout_cases, demo_classifier, mode)
            intent_holdout["sha256"] = hashlib.sha256(samples).hexdigest()
        if args.classifier == "auto" and intent_holdout:
            intent_holdout["fallbacks"] = demo_classifier.fallbacks - intent["fallbacks"]
        live_intent = None
        if args.live_intent:
            client, model = open_configured_model()
            with client:
                classifier = partial(classify_intent, client, model)
                live_intent = intent_scores(cases, lambda message: classifier(IntentRequest(message=message)).intent, "live_model")
                live_intent["model"] = model
                live_intent["tokenUsage"] = None
        with closing(open_retriever()) as retriever:
            if args.require_reranker and retriever.reranker is None:
                print("Missing local reranker assets", file=sys.stderr)
                return 2
            retrieval = evaluate(retriever, retrieval_cases)
            corpus_hash = hashlib.sha256(json.dumps(
                sorted((chunk.id, chunk.search_text) for chunk in retriever.chunks.values()), ensure_ascii=False
            ).encode()).hexdigest()
            try:
                end_to_end = (summarize_live(run_live(cases, lambda: retriever, demo_classifier), args.classifier)
                              if args.full else {"status": "not_run"})
                if args.full:
                    for result, prediction in zip(end_to_end["cases"], intent["cases"], strict=True):
                        if result["caseId"] != prediction["caseId"]:
                            raise ValueError("Misaligned benchmark predictions")
                        result["classificationPassed"] = prediction["passed"]
                        result["strictPassed"] = result["passed"] and prediction["passed"]
                    end_to_end["strictRate"] = rate(sum(r["strictPassed"] for r in end_to_end["cases"]), len(cases))
            except LiveError as error:
                end_to_end = {"status": "error", "errorCode": error.code}
        report = {
            "schemaVersion": 1, "runId": str(uuid4()),
            "startedAt": started_at, "runtime": {dependency: version(dependency) for dependency in ("langgraph", "fastembed", "qdrant-client")},
            "fingerprints": {"agentCasesSha256": hashlib.sha256(dataset).hexdigest(),
                             "retrievalCasesSha256": hashlib.sha256(args.retrieval_cases.read_bytes()).hexdigest(),
                             "corpusSha256": corpus_hash},
            "intent": intent, "retrieval": retrieval, "endToEnd": end_to_end,
            "liveIntent": live_intent, "intentHoldout": intent_holdout, "baselineLlmRequests": 0,
        }
        write_report(report, args.output)
    except (OSError, ValueError, RuntimeError, IntentLlmError) as error:
        print(f"BENCHMARK_ERROR ({type(error).__name__})", file=sys.stderr)
        return 2

    finally:
        if client_auto is not None:
            client_auto.close()

    print(f"M9 INTENT {intent['accuracy']['matched']}/{len(cases)}; RAG cases={len(retrieval_cases)}")
    if intent_holdout:
        accuracy = intent_holdout["accuracy"]
        print(f"M12 INTENT HOLDOUT {accuracy['matched']}/{accuracy['total']}")
    if "completionRate" in end_to_end:
        metric = end_to_end["completionRate"]
        print(f"M9 END_TO_END {metric['matched']}/{metric['total']}; infrastructureErrors={end_to_end['infrastructureErrors']}")
    elif end_to_end.get("status") == "error":
        print(end_to_end["errorCode"], file=sys.stderr)
    print(f"M9 REPORT {args.output / 'report.json'}")
    if end_to_end.get("status") == "error" or end_to_end.get("infrastructureErrors"):
        return 2
    if args.strict and (not all(row["passed"] for row in intent["cases"])
                        or not all(row["passed"] for row in end_to_end.get("cases", []))
                        or live_intent and not all(row["passed"] for row in live_intent["cases"])):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
