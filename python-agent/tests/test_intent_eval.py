import json
from collections import Counter
from functools import partial

import httpx2

from app.intent import Intent
from app.intent_eval import IntentCase, evaluate_cases, evaluate_routes, load_cases
from app.intent_llm import classify_intent


def test_fixed_cases_cover_all_intents_and_route_as_expected():
    cases = load_cases()

    assert Counter(case.expected_intent for case in cases) == {intent: 4 for intent in Intent}
    report = evaluate_routes(cases)

    assert report["mode"] == "routing_only"
    assert report["matched"] == report["total"] == 16
    assert report["routeMismatches"] == 0


def test_evaluation_distinguishes_misclassification_wrong_branch_and_model_failure():
    cases = [
        IntentCase(
            case_id="label", message="我想退款", expected_intent=Intent.REFUND,
            expected_next_step="COLLECT_REFUND_DETAILS",
        ),
        IntentCase(
            case_id="branch", message="电脑开不了机", expected_intent=Intent.REPAIR,
            expected_next_step="CHECK_WARRANTY",
        ),
        IntentCase(
            case_id="error", message="这台还保修吗", expected_intent=Intent.WARRANTY,
            expected_next_step="CHECK_WARRANTY",
        ),
    ]

    def model_stub(request: httpx2.Request) -> httpx2.Response:
        content = json.loads(request.content)["messages"][1]["content"]
        if content == "这台还保修吗":
            raise httpx2.ReadTimeout("local timeout", request=request)
        return httpx2.Response(200, json={"choices": [
            {"finish_reason": "stop", "message": {"content": '{"intent":"REPAIR"}'}}
        ]})

    with httpx2.Client(base_url="https://model.example/v1", transport=httpx2.MockTransport(model_stub)) as client:
        report = evaluate_cases(cases, partial(classify_intent, client, "test-model"), "live_model")

    assert report["matched"] == 0
    assert report["intentMismatches"] == report["routeMismatches"] == report["modelErrors"] == 1
    assert [row["outcome"] for row in report["cases"]] == ["intent_mismatch", "route_mismatch", "model_error"]
    assert report["cases"][2]["errorCode"] == "LLM_TIMEOUT"
