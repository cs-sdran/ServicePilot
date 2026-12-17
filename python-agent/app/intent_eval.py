import argparse
import json
import sys
from collections import Counter
from collections.abc import Callable
from functools import partial
from pathlib import Path
from typing import Literal

from pydantic import TypeAdapter

from app.intent import Intent, IntentRequest, IntentResult
from app.intent_graph import NextStep, build_intent_graph
from app.intent_llm import IntentLlmError, classify_intent, open_configured_model

CASES_PATH = Path(__file__).resolve().parents[1] / "evaluation" / "intent_cases.json"
EvalMode = Literal["routing_only", "live_model"]


class IntentCase(IntentRequest):
    case_id: str
    expected_intent: Intent
    expected_next_step: NextStep


def load_cases(path: Path = CASES_PATH) -> list[IntentCase]:
    cases = TypeAdapter(list[IntentCase]).validate_json(path.read_bytes())
    if not cases or len({case.case_id for case in cases}) != len(cases):
        raise ValueError("Evaluation cases must contain unique IDs and cannot be empty.")
    if len({case.message for case in cases}) != len(cases):
        raise ValueError("Evaluation cases must contain unique normalized messages.")
    return cases


def evaluate_cases(
    cases: list[IntentCase], classifier: Callable[[IntentRequest], IntentResult], mode: EvalMode
) -> dict:
    graph = build_intent_graph(classifier)
    rows = []
    counts: Counter[str] = Counter()
    for case in cases:
        row = {
            "caseId": case.case_id,
            "expectedIntent": case.expected_intent,
            "expectedNextStep": case.expected_next_step,
        }
        try:
            actual = graph.invoke({"message": case.message})
        except IntentLlmError as error:
            outcome = "model_error"
            row["errorCode"] = error.code
        else:
            row["actualIntent"] = actual["intent"]
            row["actualNextStep"] = actual["next_step"]
            if actual["intent"] != case.expected_intent:
                outcome = "intent_mismatch"
            elif actual["next_step"] != case.expected_next_step:
                outcome = "route_mismatch"
            else:
                outcome = "matched"
        row["outcome"] = outcome
        rows.append(row)
        counts[outcome] += 1

    return {
        "mode": mode,
        "total": len(cases),
        "matched": counts["matched"],
        "intentMismatches": counts["intent_mismatch"],
        "routeMismatches": counts["route_mismatch"],
        "modelErrors": counts["model_error"],
        "cases": rows,
    }


def evaluate_routes(cases: list[IntentCase]) -> dict:
    expected_labels = {case.message: case.expected_intent for case in cases}

    def fixed_classifier(request: IntentRequest) -> IntentResult:
        return IntentResult(intent=expected_labels[request.message])

    return evaluate_cases(cases, fixed_classifier, "routing_only")


def main() -> int:
    parser = argparse.ArgumentParser(description="Evaluate the M3 intent labels and routing on fixed simulated messages.")
    parser.add_argument("--live", action="store_true", help="Use the configured model over HTTP; may incur provider charges")
    args = parser.parse_args()

    try:
        cases = load_cases()
    except (OSError, ValueError) as error:
        print(f"EVAL_CASES_ERROR: {error}", file=sys.stderr)
        return 2

    try:
        if args.live:
            client, model = open_configured_model()
            with client:
                report = evaluate_cases(cases, partial(classify_intent, client, model), "live_model")
            report["model"] = model
        else:
            report = evaluate_routes(cases)
    except IntentLlmError as error:
        print(f"{error.code}: {error}", file=sys.stderr)
        return 2

    print(json.dumps(report, indent=2))
    return 0 if report["matched"] == report["total"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
