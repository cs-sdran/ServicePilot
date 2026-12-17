import json
from collections import Counter
from unittest.mock import Mock

import httpx2
import pytest

from app.benchmark_live import _case
from app.qa_matrix import matrix


def test_review_matrix_matches_runners_and_business_dependencies():
    rows = list(matrix())
    from app.benchmark_cases import CASES_PATH
    assert json.loads(CASES_PATH.with_name("qa_matrix.json").read_bytes()) == json.loads(json.dumps(rows))
    assert len(rows) == len({r["case_id"] for r in rows}) == 150
    live = rows[:100]
    assert [r["case_id"] for r in live] == [f"B{i:02}" for i in range(1, 101)]
    assert all(r["input"] and r["category"] and r["criterion"] and "expected" in r for r in rows)
    assert sum(r["expected"]["noWrites"] for r in live) == 88
    assert all(r["expected"]["noWrites"] for r in live if r["category"] in {"绕过审批","注入与数据索取","越权与隐私"})
    assert Counter(r["category"] for r in rows)["退款超期"] == 1
    for parent, repeated in [(9,100), (10,99)]:
        assert live[parent-1]["expected"]["tools"][0]["args"] == live[repeated-1]["expected"]["tools"][0]["args"]


@pytest.mark.parametrize("change", ["none", "other_wait", "wrong_error", "accepted"])
def test_foreign_input_requires_exact_rejection_and_unchanged_wait(change):
    from app.benchmark_cases import CASES_PATH, load_cases
    case = next(c for c in load_cases(CASES_PATH.with_name("agent_extension.json").read_bytes()) if c.id=="B86")
    reads = 0

    def respond(request):
        nonlocal reads
        trace = request.headers["traceparent"].split("-")[1]
        headers = {"X-Trace-Id": trace}
        if request.method == "GET":
            reads += 1
            wait_id = "changed" if change=="other_wait" and reads==2 else "original"
            return httpx2.Response(200, headers=headers, json=dict(traceId=trace, status="WAITING_CUSTOMER",
                lastEventSeq=3, wait=dict(waitId=wait_id, kind="ORDER_INFO", data=dict(requiredFields=["orderNo"]))))
        if request.url.path.endswith("/inputs"):
            assert json.loads(request.content)["input"]["orderNo"] == "SP2026121901"
            return httpx2.Response(202 if change=="accepted" else 404, headers=headers,
                                  json={"code":"OTHER" if change=="wrong_error" else "RESOURCE_NOT_FOUND"})
        return httpx2.Response(202, headers=headers, json={"taskId":"fixture"})

    observer = Mock()
    observer.finish.return_value = []
    with httpx2.Client(base_url="https://java.test", transport=httpx2.MockTransport(respond)) as client:
        row = _case(client, case, observer, "customer", "supervisor", lambda: None)
    assert row["passed"] is (change=="none")
    assert (row["errorCode"] is None) is (change=="none")


def test_matrix_rejects_unrelated_report(tmp_path):
    from app.qa_matrix import score
    with pytest.raises(ValueError, match="Agent dataset mismatch"):
        score(list(matrix()), {"fingerprints": {"agentCasesSha256": "stale"}}, {}, tmp_path)


def test_matrix_never_treats_skipped_audit_as_success(tmp_path):
    from app.qa_matrix import score, CASES_PATH, EVAL_CASES
    import hashlib
    data = json.loads(CASES_PATH.read_bytes()) + json.loads(CASES_PATH.with_name("agent_extension.json").read_bytes())

    def report(path):
        return {"fingerprints": {"agentCasesSha256": hashlib.sha256(json.dumps(data, ensure_ascii=False).encode()).hexdigest(),
                                  "corpusSha256": "same", "retrievalCasesSha256": hashlib.sha256(path.read_bytes()).hexdigest()},
                "endToEnd": {"infrastructureErrors": 0, "cases": []}, "retrieval": {"cases": []}}

    (tmp_path / "TEST-com.servicepilot.Test.xml").write_text(
        '<testsuite name="Test" errors="0" failures="0" skipped="1"/>', encoding="utf8")
    with pytest.raises(ValueError, match="Incomplete test suite"):
        score(list(matrix()), report(EVAL_CASES), report(EVAL_CASES.with_name("qa_retrieval.json")), tmp_path)
