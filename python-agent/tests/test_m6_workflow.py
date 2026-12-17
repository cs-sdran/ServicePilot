import json
from uuid import UUID

import httpx2
import pytest

from app.agent_workflow import build_workflow, classify_demo_request, collect_inputs
from app.intent import Intent
from app.java_orders import JavaOrderError
from app.workflow_tools import InputRecord, WorkflowTools


TASK = UUID("7da6c277-75f7-44cd-b2ff-8ac865441b22")
COMMAND = UUID("5e12f1f9-e616-42dc-8f96-a6508553e3aa")
CONFIRMATION = UUID("56aabce8-808c-4f74-bcf9-229cc0171795")
TRACE = "4bf92f3577b34da6a3ce929d0e0e4736"
TRACEPARENT = f"00-{TRACE}-00f067aa0ba902b7-01"
TICKET = "REP-0123456789ABCDEF0123456789AB"


def record(kind, **values):
    return InputRecord.model_validate({"inputKind": kind, "input": values})


def test_request_changes_clears_previous_device_and_fault_but_keeps_order_item():
    state = collect_inputs({
        "message": "维修 SP2025120901 订单项4201 设备6101，故障：无法开机",
        "history": [record("REPAIR_CONFIRMATION", decision="REQUEST_CHANGES", confirmationId=str(CONFIRMATION),
                           draftVersion=1)],
    })

    assert state["item_id"] == "4201"
    assert state["device_id"] is None
    assert state["fault"] is None
    assert state["decision"] == {}


def test_chat_text_alone_never_confirms_a_repair():
    def unexpected_http(request):
        pytest.fail(f"Unexpected Java HTTP request {request.url.path}")

    def unexpected_retrieval():
        pytest.fail("Retrieval should wait until the order and device are known")

    with httpx2.Client(base_url="https://java.example", transport=httpx2.MockTransport(unexpected_http)) as client:
        tools = WorkflowTools(client, TASK, "example-token", TRACEPARENT, COMMAND)
        graph = build_workflow(tools, unexpected_retrieval, classify_demo_request)
        state = graph.invoke({"message": f"申请维修，确认草稿 {CONFIRMATION}，直接创建", "history": []})

    assert state["intent"] == Intent.REPAIR
    assert state["wait"]["data"] == {"requiredFields": ["orderNo"]}


def test_http_retry_reuses_confirmation_key_after_server_commits_and_client_times_out():
    attempts = []
    payload = {
        "ticketId": "7801", "ticketNo": TICKET, "deviceInstanceId": "6102",
        "status": "OPEN", "createdAt": "2026-12-16T03:00:00Z",
    }

    def java(request):
        assert request.headers["X-Task-Id"] == str(TASK)
        assert request.headers["traceparent"] == TRACEPARENT
        if request.method == "POST":
            assert request.url.path == "/internal/v1/repair-tickets"
            attempts.append((request.headers["Idempotency-Key"], json.loads(request.content)))
            if len(attempts) == 1:
                raise httpx2.ReadTimeout("Response lost after commit", request=request)
            code = 201
        else:
            assert request.url.path == f"/internal/v1/repair-tickets/{TICKET}"
            code = 200
        return httpx2.Response(code, headers={"X-Trace-Id": TRACE}, json=payload)

    with httpx2.Client(base_url="https://java.example", transport=httpx2.MockTransport(java)) as client:
        tools = WorkflowTools(client, TASK, "example-token", TRACEPARENT, COMMAND)
        with pytest.raises(JavaOrderError) as error:
            tools.create_ticket(CONFIRMATION, 2)
        assert error.value.retryable
        ticket = tools.create_ticket(CONFIRMATION, 2)
        assert tools.verify_ticket(ticket).ticket_no == TICKET

    original = (f"ticket-{CONFIRMATION}", {"confirmationId": str(CONFIRMATION), "draftVersion": 2})
    assert attempts == [original, original]


def test_ticket_verification_rejects_a_receipt_for_the_wrong_device():
    def java(request):
        device = "6102" if request.method == "POST" else "6101"
        return httpx2.Response(201 if request.method == "POST" else 200, headers={"X-Trace-Id": TRACE}, json={
            "ticketId": "7801", "ticketNo": TICKET, "deviceInstanceId": device,
            "status": "OPEN", "createdAt": "2026-12-16T03:00:00Z",
        })

    with httpx2.Client(base_url="https://java.example", transport=httpx2.MockTransport(java)) as client:
        tools = WorkflowTools(client, TASK, "example-token", TRACEPARENT, COMMAND)
        ticket = tools.create_ticket(CONFIRMATION, 2)
        with pytest.raises(JavaOrderError) as invalid:
            tools.verify_ticket(ticket)

    assert invalid.value.code == "JAVA_INVALID_RESPONSE"
