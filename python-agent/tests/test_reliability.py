import json
from datetime import date
from types import SimpleNamespace
from unittest.mock import Mock
from uuid import UUID

import httpx2
import pytest
from fastapi.testclient import TestClient

from app.agent_worker import StartCommand, workflow_events
from app.agent_workflow import build_workflow, classify_demo_request
from app.intent import Intent, IntentRequest
from app.intent_llm import LLM_RESPONSE_LIMIT, IntentLlmError, classify_intent
from app.java_orders import JavaOrderError, query_order
from app.main import app

TASK = UUID("7da6c277-75f7-44cd-b2ff-8ac865441b22")
MESSAGE = UUID("5e12f1f9-e616-42dc-8f96-a6508553e3aa")
TRACE = "4bf92f3577b34da6a3ce929d0e0e4736"
TRACEPARENT = f"00-{TRACE}-00f067aa0ba902b7-01"
ORDER = "SP2025120901"


def completion(content):
    return httpx2.Response(200, json={"choices": [{"finish_reason": "stop", "message": {"content": content}}]})


def test_model_only_receives_redacted_intent_text():
    message = (
        "我要维修 SP2025120901，手机 13800138000，a@test.example，"
        "SN:DEMO-014-B，Bearer abc.secret123，密码：my-test-password"
    )

    def model(request):
        prompt = json.loads(request.content)["messages"][1]["content"]
        assert "我要维修" in prompt
        assert "已脱敏" in prompt
        for sensitive in (ORDER, "13800138000", "a@test.example", "DEMO-014-B", "abc.secret123", "my-test-password"):
            assert sensitive not in prompt
        return completion('{"intent":"REPAIR"}')

    with httpx2.Client(base_url="https://model.example/v1", transport=httpx2.MockTransport(model)) as client:
        assert classify_intent(client, "model", IntentRequest(message=message)).intent == Intent.REPAIR


@pytest.mark.parametrize(("response", "code", "retryable"), [
    (completion('{"intent":"WARRANTY","intent":"REFUND"}'), "LLM_INVALID_OUTPUT", False),
    (httpx2.Response(200, content=b"x" * (LLM_RESPONSE_LIMIT + 1)), "LLM_INVALID_RESPONSE", False),
    (httpx2.Response(429, text="private vendor detail"), "LLM_HTTP_ERROR", True),
    (httpx2.Response(503, text="private vendor detail"), "LLM_HTTP_ERROR", True),
    (httpx2.Response(403, text="private vendor detail"), "LLM_HTTP_ERROR", False),
])
def test_model_protocol_errors_are_bounded_and_do_not_echo_vendor_details(response, code, retryable):
    with httpx2.Client(base_url="https://model.example/v1", transport=httpx2.MockTransport(lambda _: response)) as client:
        with pytest.raises(IntentLlmError) as error:
            classify_intent(client, "model", IntentRequest(message="设备故障"))
    assert error.value.code == code
    assert error.value.retryable == retryable
    assert "private vendor detail" not in str(error.value)


def test_public_validation_error_does_not_echo_the_rejected_value():
    with TestClient(app) as client:
        response = client.post("/dev/v1/intent/route", json={"message": "保修", "apiKey": "never-echo-this"})
    assert response.status_code == 422
    assert response.json()["detail"]["code"] == "VALIDATION_FAILED"
    assert "never-echo-this" not in response.text


@pytest.mark.parametrize(("status", "body", "code", "retryable"), [
    (403, {"code": "TASK_OPERATION_FORBIDDEN", "retryable": True}, "TASK_OPERATION_FORBIDDEN", False),
    (409, {"code": "IDEMPOTENCY_CONFLICT", "retryable": True}, "IDEMPOTENCY_CONFLICT", False),
    (502, None, "JAVA_HTTP_ERROR", True),
    (500, {"code": "PRIVATE_TOKEN_NOT_ALLOWLISTED", "retryable": False}, "JAVA_HTTP_ERROR", True),
])
def test_java_gateway_policy_does_not_trust_error_flags_or_body(status, body, code, retryable):
    def handler(_):
        if body is None:
            return httpx2.Response(status, text="private proxy detail")
        return httpx2.Response(status, json={**body, "traceId": TRACE}, headers={"X-Trace-Id": TRACE})

    with httpx2.Client(base_url="http://127.0.0.1:8080", transport=httpx2.MockTransport(handler)) as client:
        with pytest.raises(JavaOrderError) as error:
            query_order(client, order_no=ORDER, task_id=TASK, service_token="worker-token", traceparent=TRACEPARENT)
    assert error.value.code == code
    assert error.value.retryable == retryable
    assert "private proxy detail" not in str(error.value)


@pytest.mark.parametrize("message", [f"保修 {ORDER} 订单项4201", f"维修 {ORDER} 订单项4201，故障：黑屏 13800138000"])
def test_knowledge_failure_preserves_java_result_or_leaves_an_unconfirmed_draft(message, caplog):
    tools = Mock()
    tools.task_id = TASK
    tools.command_id = MESSAGE
    device = SimpleNamespace(device_instance_id="6102")
    item = SimpleNamespace(order_item_id="4201", model="DEMO-14", devices=[device])
    tools.order.return_value = SimpleNamespace(order_no=ORDER, items=[item])
    tools.warranty.return_value = SimpleNamespace(
        order_item_id="4201", status="IN_WARRANTY", evaluated_on=date(2026, 12, 9),
        signed_on=date(2025, 12, 9), expires_on=date(2026, 12, 9), reason_code=None,
        rule=SimpleNamespace(version=1, source_ref="mock-policy/w-demo14/v1", term_months=12),
    )
    tools.draft.return_value = SimpleNamespace(confirmation_id=TASK)

    queries = []

    def rankings(query, *args, **kwargs):
        queries.append(query)
        raise OSError("private knowledge backend detail")

    graph = build_workflow(tools, lambda: SimpleNamespace(rankings=rankings), classify_demo_request)
    result = graph.invoke({"message": message, "history": []})
    if message.startswith("保修"):
        assert result["result"]["refs"]["warrantyStatus"] == "IN_WARRANTY"
        assert result["result"]["flags"] == ["EVIDENCE_INSUFFICIENT"]
    else:
        assert result["wait"]["kind"] == "REPAIR_CONFIRMATION"
        assert "证据不足" in tools.draft.call_args.args[-1]
    tools.create_ticket.assert_not_called()
    assert queries and "13800138000" not in queries[0]
    assert "private knowledge backend detail" not in caplog.text


def test_model_failure_retries_with_a_limit_and_never_reaches_a_business_tool():
    command = StartCommand.model_validate({
        "schemaVersion": 1, "taskId": TASK, "traceId": TRACE, "messageId": MESSAGE, "traceparent": TRACEPARENT,
        "type": "agent.task.start.v1", "occurredAt": "2026-12-16T04:00:00Z", "payload": {},
    })

    def java(request):
        assert request.url.path.endswith("/context")
        return httpx2.Response(200, json={"taskId": str(TASK), "customerId": "7001", "status": "QUEUED",
                                         "requestText": "我想申请维修"}, headers={"X-Trace-Id": TRACE})

    with httpx2.Client(base_url="http://127.0.0.1:8080", transport=httpx2.MockTransport(java)) as client:
        classifier = Mock(side_effect=IntentLlmError("LLM_TIMEOUT", "private model detail", retryable=True))
        options = {"retrieve": Mock(), "classifier": classifier}
        for count in (0, 1):
            with pytest.raises(JavaOrderError) as error:
                workflow_events(command, client, "worker-token", count, **options)
            assert error.value.code == "LLM_TIMEOUT"
        events = workflow_events(command, client, "worker-token", 2, **options)
        assert [item["payload"]["eventType"] for item in events] == ["STARTED", "FAILED"]
        assert "private model detail" not in str(events)
        options["retrieve"].assert_not_called()
