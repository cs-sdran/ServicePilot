import json
from contextlib import closing
from dataclasses import dataclass
from unittest.mock import Mock

import httpx2
import pika
from pika.data import LongLong
import pytest

from app.agent_worker import EVENT_KEY, handle_delivery, open_journal

TASK_ID = "7da6c277-75f7-44cd-b2ff-8ac865441b22"
MESSAGE_ID = "5e12f1f9-e616-42dc-8f96-a6508553e3aa"
TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
COMMAND = {
    "schemaVersion": 1, "messageId": MESSAGE_ID, "type": "agent.task.start.v1", "taskId": TASK_ID,
    "traceId": TRACE_ID, "traceparent": f"00-{TRACE_ID}-00f067aa0ba902b7-01",
    "occurredAt": "2026-12-15T07:00:00Z", "payload": {},
}
PROPERTIES = pika.BasicProperties(message_id=MESSAGE_ID, correlation_id=TASK_ID, type="agent.task.start.v1")


@dataclass
class Delivery:
    delivery_tag: int = 1


def run_delivery(channel, db, java, *, command=COMMAND, properties=PROPERTIES):
    handle_delivery(channel, Delivery(), properties, json.dumps(command).encode(), db=db, java=java, token="worker-token")


def java_response(status, data):
    return httpx2.Response(status, json=data, headers={"X-Trace-Id": TRACE_ID})


def java_client(handler):
    return httpx2.Client(base_url="https://java.example", transport=httpx2.MockTransport(handler))


def read_published(channel):
    return [json.loads(call.args[2]) for call in channel.basic_publish.call_args_list]


def test_recovery_after_unconfirmed_publish_reuses_events_without_requerying_java(tmp_path):
    seen_paths = []

    def handler(request):
        assert request.headers["Authorization"] == "Bearer worker-token"
        assert request.headers["X-Task-Id"] == TASK_ID
        assert request.headers["traceparent"].split("-")[1] == TRACE_ID
        seen_paths.append(request.url.path)
        if request.url.path.endswith("/context"):
            return java_response(200, {"taskId": TASK_ID, "customerId": "7001", "status": "QUEUED",
                                       "requestText": "请查一下 SP2025120901"})
        assert request.url.path == "/internal/v1/orders/SP2025120901"
        return java_response(200, {"orderNo": "SP2025120901", "status": "SIGNED", "items": []})

    first = Mock()
    first.basic_publish.side_effect = pika.exceptions.UnroutableError([])
    second = Mock()
    path = tmp_path / "journal.sqlite"
    with java_client(handler) as java:
        with closing(open_journal(path)) as db:
            run_delivery(first, db, java)
        with closing(open_journal(path)) as db:
            run_delivery(second, db, java, command=dict(reversed(list(COMMAND.items()))))

    first.basic_reject.assert_called_once_with(1, requeue=True)
    first.basic_ack.assert_not_called()
    assert len(seen_paths) == 2
    assert [call[0] for call in second.method_calls] == ["basic_publish", "basic_publish", "basic_ack"]
    started, completed = read_published(second)
    assert started == read_published(first)[0]
    assert started["payload"]["eventSeq"] == 1
    assert completed["payload"]["eventSeq"] == 2
    assert completed["payload"]["data"]["refs"] == {"reasonCode": "ORDER_LOOKUP_COMPLETED", "orderNo": "SP2025120901"}
    for call in second.basic_publish.call_args_list:
        assert call.args[1] == EVENT_KEY and call.kwargs["mandatory"] is True
        assert call.kwargs["properties"].delivery_mode == 2


@pytest.mark.parametrize("message", ["请查我的订单", "查 SP2025120901 或 SP2025121001"])
def test_missing_or_ambiguous_order_reference_requests_one_order(tmp_path, message):
    def handler(request):
        assert request.url.path.endswith("/context")
        return java_response(200, {"taskId": TASK_ID, "customerId": "7001", "status": "QUEUED", "requestText": message})

    channel = Mock()
    with closing(open_journal(tmp_path / "journal.sqlite")) as db, java_client(handler) as java:
        run_delivery(channel, db, java)
    assert read_published(channel)[1]["payload"]["data"]["refs"] == {"reasonCode": "ORDER_NUMBER_REQUIRED"}


def test_transient_timeout_retries_then_emits_a_terminal_failure(tmp_path):
    def handler(request):
        raise httpx2.ReadTimeout("test timeout", request=request)

    channel = Mock()
    with closing(open_journal(tmp_path / "journal.sqlite")) as db, java_client(handler) as java:
        run_delivery(channel, db, java)
        channel.basic_reject.assert_called_once_with(1, requeue=True)
        channel.basic_publish.assert_not_called()
        last = pika.BasicProperties(message_id=MESSAGE_ID, correlation_id=TASK_ID, type=COMMAND["type"],
                                    headers={"x-delivery-count": LongLong(2)})
        run_delivery(channel, db, java, properties=last)

    finish = read_published(channel)[1]["payload"]
    assert finish["eventType"] == "FAILED"
    assert finish["errorCode"] == "JAVA_TIMEOUT"
    channel.basic_ack.assert_called_once_with(1)


def test_rejects_inconsistent_command_metadata_before_java_io(tmp_path):
    channel = Mock()
    with closing(open_journal(tmp_path / "journal.sqlite")) as db, java_client(Mock()) as java:
        run_delivery(channel, db, java, properties=pika.BasicProperties(message_id=str(TASK_ID)))
    channel.basic_reject.assert_called_once_with(1, requeue=False)
    channel.basic_publish.assert_not_called()


@pytest.mark.parametrize("missing_context", [True, False])
def test_distinguishes_an_inaccessible_task_from_an_inaccessible_order(tmp_path, missing_context):
    def handler(request):
        if request.url.path.endswith("/context") and not missing_context:
            return java_response(200, {"taskId": TASK_ID, "customerId": "7001", "status": "QUEUED",
                                       "requestText": "请查 SP2025120901"})
        return java_response(404, {"code": "RESOURCE_NOT_FOUND", "retryable": False, "traceId": TRACE_ID})

    channel = Mock()
    with closing(open_journal(tmp_path / "journal.sqlite")) as db, java_client(handler) as java:
        run_delivery(channel, db, java)

    finish = read_published(channel)[1]["payload"]
    if missing_context:
        assert finish["eventType"] == "FAILED"
        assert finish["errorCode"] == "RESOURCE_NOT_FOUND"
    else:
        assert finish["eventType"] == "COMPLETED"
        assert finish["data"]["refs"]["reasonCode"] == "RESOURCE_NOT_FOUND"
