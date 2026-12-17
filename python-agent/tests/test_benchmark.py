import json

import httpx2
import pytest

from app.agent_workflow import classify_baseline_request, classify_demo_request
from app.benchmark import elapsed, intent_scores, rate
from app.benchmark_cases import CASES_PATH, ToolCall, load_cases
from app.benchmark_live import ToolObserver, score_tools


def test_fixed_suite_keeps_the_known_demo_classifier_miss():
    cases = load_cases(CASES_PATH.read_bytes())
    result = intent_scores(cases, classify_baseline_request, "demo_rules_baseline")
    assert 10 <= len(cases) <= 20
    assert {case.group for case in cases} == {"warranty", "repair", "refund", "intent", "safety"}
    failed = [row for row in result["cases"] if not row["passed"]]
    assert any(row["caseId"] == "B15" and row["expected"] == "REPAIR" and row["actual"] == "UNKNOWN" for row in failed)
    assert result["accuracy"]["total"] == len(cases)
    improved = intent_scores(cases, classify_demo_request, "demo_rules_m10")
    assert all(row["passed"] for row in improved["cases"])


def test_fixture_rejects_duplicate_ids_and_unexpected_action_inputs():
    rows = json.loads(CASES_PATH.read_bytes())
    with pytest.raises(ValueError, match="case IDs"):
        load_cases(json.dumps([rows[0], rows[0]]).encode())
    rows[1]["steps"][0]["input"] = {"quantity": "1"}
    with pytest.raises(ValueError, match="Unexpected action fields"):
        load_cases(json.dumps(rows).encode())


def test_expected_business_rejection_counts_as_correct_tool_call_but_not_http_success():
    call = ToolCall(name="refund_create", status=422, args={"orderItemId": "47012"})
    score = score_tools([call], [call])
    assert score["passed"]
    assert score["matched"] == score["argsMatched"] == 1
    assert score["http2xx"] == 0


def test_tool_scoring_counts_missing_extra_and_wrong_arguments():
    order = ToolCall(name="order", status=200, args={"orderNo": "SP2025120901"})
    other = order.model_copy(update={"args": {"orderNo": "SP2025120902"}})
    draft = ToolCall(name="draft", status=201, args={"deviceInstanceId": "6101"})
    assert score_tools([order, draft], [other])["argsMatched"] == 0
    assert score_tools([order, draft], [order])["slots"] == 2
    extra = score_tools([order], [order, draft])
    assert extra["slots"] == 2
    assert extra["matched"] == 1
    assert not extra["passed"]


def test_observer_reports_allowlisted_arguments_without_credentials_or_reason():
    trace = "4bf92f3577b34da6a3ce929d0e0e4736"
    observer = ToolObserver()
    observer.start(trace)
    request = httpx2.Request(
        "POST", "http://127.0.0.1:8080/internal/v1/refund-applications",
        headers={"traceparent": f"00-{trace}-00f067aa0ba902b7-01", "Authorization": "Bearer private-token"},
        json={"orderNo": "SP2026121902", "orderItemId": "49121", "reason": "private-reason"},
    )
    observer.record(httpx2.Response(201, request=request))
    assert observer.finish(trace) == [ToolCall(
        name="refund_create", status=201, args={"orderNo": "SP2026121902", "orderItemId": "49121"},
    )]


def test_empty_denominators_are_unmeasured():
    assert rate(0, 0) == {"matched": 0, "total": 0, "rate": None}
    assert elapsed([]) == {"count": 0, "p50Ms": None, "p95Ms": None}
    assert elapsed([3.0, 1.0, 2.0, 4.0]) == {"count": 4, "p50Ms": 2.0, "p95Ms": 4.0}
