from datetime import date, timedelta
from uuid import UUID

import httpx2
import pytest

from app.java_orders import JavaOrderError, query_order

TASK_ID = UUID("7da6c277-75f7-44cd-b2ff-8ac865441b22")
TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
TRACEPARENT = f"00-{TRACE_ID}-00f067aa0ba902b7-01"
ORDER_NO = "SP2025120901"
QUERY_ARGS = {
    "order_no": ORDER_NO,
    "task_id": TASK_ID,
    "service_token": "example-service-token",
    "traceparent": TRACEPARENT,
}


@pytest.fixture
def order_payload():
    return {
        "orderNo": ORDER_NO,
        "status": "PARTIALLY_SIGNED",
        "items": [
            {
                "orderItemId": "4201", "productId": "81", "productName": "模拟电脑", "model": "DEMO-14",
                "quantity": 2, "status": "SIGNED", "deliveredAt": "2025-12-09T10:00:00+08:00",
                "signedOn": "2025-12-09", "devices": [{"deviceInstanceId": "6101", "serialNumber": "DEMO-014-A"}],
            },
            {
                "orderItemId": "4202", "productId": "82", "productName": "模拟显示器", "model": "DEMO-24",
                "quantity": 1, "status": "PENDING_SIGNATURE", "deliveredAt": None, "signedOn": None, "devices": [],
            },
        ],
    }


def java_client(handler):
    return httpx2.Client(base_url="https://java.example", transport=httpx2.MockTransport(handler))


def test_sends_task_context_and_reads_signed_and_unsigned_items(order_payload):
    def handler(request):
        assert request.method == "GET"
        assert request.url == httpx2.URL(f"https://java.example/internal/v1/orders/{ORDER_NO}")
        assert request.headers["Authorization"] == "Bearer example-service-token"
        assert request.headers["X-Task-Id"] == str(TASK_ID)
        assert request.headers["traceparent"] == TRACEPARENT
        return httpx2.Response(200, json=order_payload, headers={"X-Trace-Id": TRACE_ID})

    with java_client(handler) as client:
        order = query_order(client, **QUERY_ARGS)

    assert order.order_no == ORDER_NO
    signed, pending = order.items
    assert signed.order_item_id == "4201"
    assert signed.delivered_at.utcoffset() == timedelta(hours=8)
    assert signed.signed_on == date(2025, 12, 9)
    assert signed.devices[0].device_instance_id == "6101"
    assert pending.delivered_at is None and pending.signed_on is None
    assert pending.devices == []


@pytest.mark.parametrize(
    ("status", "code", "retryable"),
    [(403, "TASK_OPERATION_FORBIDDEN", False), (404, "RESOURCE_NOT_FOUND", False), (503, "SERVICE_UNAVAILABLE", True)],
)
def test_preserves_java_error_metadata_without_copying_message(status, code, retryable):
    def handler(request):
        payload = {"code": code, "retryable": retryable, "traceId": TRACE_ID, "message": "internal details"}
        return httpx2.Response(status, json=payload, headers={"X-Trace-Id": TRACE_ID})

    with java_client(handler) as client, pytest.raises(JavaOrderError) as error:
        query_order(client, **QUERY_ARGS)

    assert error.value.code == code
    assert error.value.status_code == status
    assert error.value.trace_id == TRACE_ID
    assert error.value.retryable is retryable
    assert "internal details" not in str(error.value)


@pytest.mark.parametrize(
    "response",
    [
        httpx2.Response(200, json={"orderNo": ORDER_NO}, headers={"X-Trace-Id": TRACE_ID}),
        httpx2.Response(200, json={"orderNo": ORDER_NO, "status": "SIGNED", "items": []}),
        httpx2.Response(200, json={"orderNo": "DIFFERENT-ORDER", "status": "SIGNED", "items": []},
                        headers={"X-Trace-Id": TRACE_ID}),
    ],
)
def test_rejects_unusable_success_response(response):
    with java_client(lambda request: response) as client, pytest.raises(JavaOrderError) as error:
        query_order(client, **QUERY_ARGS)

    assert error.value.code == "JAVA_INVALID_RESPONSE"


def test_rejects_a_numeric_business_id(order_payload):
    order_payload["items"][0]["orderItemId"] = 4201
    response = httpx2.Response(200, json=order_payload, headers={"X-Trace-Id": TRACE_ID})

    with java_client(lambda request: response) as client, pytest.raises(JavaOrderError) as error:
        query_order(client, **QUERY_ARGS)

    assert error.value.code == "JAVA_INVALID_RESPONSE"


def test_does_not_follow_redirects_with_service_credentials():
    def handler(request):
        assert request.url.host == "java.example"
        return httpx2.Response(307, headers={"Location": "https://redirect.example/"})

    with java_client(handler) as client, pytest.raises(JavaOrderError) as error:
        query_order(client, **QUERY_ARGS)

    assert error.value.status_code == 307


@pytest.mark.parametrize(
    ("overrides", "code"),
    [
        ({"order_no": "../orders"}, "INVALID_ORDER_NUMBER"),
        ({"service_token": ""}, "INVALID_SERVICE_TOKEN"),
        ({"task_id": "not-a-uuid"}, "INVALID_TASK_ID"),
        ({"traceparent": f"00-{'0' * 32}-00f067aa0ba902b7-01"}, "INVALID_TRACE_CONTEXT"),
    ],
)
def test_validates_request_before_network_io(overrides, code):
    def handler(request):
        pytest.fail("Invalid input must not send an HTTP request")

    with java_client(handler) as client, pytest.raises(JavaOrderError) as error:
        query_order(client, **{**QUERY_ARGS, **overrides})

    assert error.value.code == code


@pytest.mark.parametrize(
    ("exception", "code", "retryable"),
    [(httpx2.ReadTimeout, "JAVA_TIMEOUT", True), (httpx2.ConnectError, "JAVA_CONNECTION_FAILED", False)],
)
def test_classifies_transport_failures(exception, code, retryable):
    def handler(request):
        raise exception("transport error", request=request)

    with java_client(handler) as client, pytest.raises(JavaOrderError) as error:
        query_order(client, **QUERY_ARGS)

    assert error.value.code == code
    assert error.value.retryable is retryable
    assert error.value.trace_id == TRACE_ID
