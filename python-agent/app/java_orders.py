import re
from contextlib import nullcontext
from datetime import date
from typing import Annotated, Literal
from urllib.parse import quote
from uuid import UUID

import httpx2
from opentelemetry.trace import SpanKind, StatusCode
from pydantic import AwareDatetime, BaseModel, Field, StringConstraints, ValidationError

from app.telemetry import current_traceparent, span

ORDER_TIMEOUT = httpx2.Timeout(5.0, connect=2.0)
TRACEPARENT = re.compile(r"00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}")
BEARER_TOKEN = re.compile(r"[A-Za-z0-9._~+/\-]+=*")
DecimalId = Annotated[str, StringConstraints(pattern=r"^[0-9]+$")]
RETRYABLE_HTTP_STATUSES = frozenset({408, 429, 500, 502, 503, 504})
JAVA_ERROR_CODES = frozenset({
    "UNAUTHENTICATED", "FORBIDDEN", "TASK_OPERATION_FORBIDDEN", "RESOURCE_NOT_FOUND",
    "VALIDATION_FAILED", "IDEMPOTENCY_KEY_REQUIRED", "IDEMPOTENCY_CONFLICT", "SERVICE_UNAVAILABLE",
    "INTERNAL_ERROR", "UPSTREAM_TIMEOUT", "RATE_LIMITED", "TASK_WAIT_MISMATCH", "TASK_STATE_CONFLICT",
    "WARRANTY_ITEM_MISMATCH", "ORDER_ITEM_NOT_SERVICEABLE", "REPAIR_DEVICE_MISMATCH",
    "REPAIR_CONFIRMATION_REQUIRED", "REPAIR_CONFIRMATION_EXPIRED", "REPAIR_DRAFT_VERSION_MISMATCH",
    "REFUND_ALREADY_APPROVED", "REFUND_ALREADY_EXISTS", "REFUND_POLICY_CONFIG_ERROR",
    "REFUND_INELIGIBLE", "REFUND_ELIGIBILITY_UNDETERMINED", "APPROVAL_ALREADY_DECIDED",
})


class OrderDevice(BaseModel):
    device_instance_id: DecimalId = Field(alias="deviceInstanceId")
    serial_number: str = Field(alias="serialNumber")


class OrderItem(BaseModel):
    order_item_id: DecimalId = Field(alias="orderItemId")
    product_id: DecimalId = Field(alias="productId")
    product_name: str = Field(alias="productName")
    model: str
    quantity: int = Field(ge=1, le=65535)
    status: Literal["PENDING_SIGNATURE", "SIGNED", "CANCELLED"]
    delivered_at: AwareDatetime | None = Field(alias="deliveredAt")
    signed_on: date | None = Field(alias="signedOn")
    devices: list[OrderDevice]


class OrderDetail(BaseModel):
    order_no: str = Field(alias="orderNo")
    status: Literal["PLACED", "PARTIALLY_SIGNED", "SIGNED", "CANCELLED"]
    items: list[OrderItem]


class TaskContext(BaseModel):
    task_id: UUID = Field(alias="taskId")
    customer_id: DecimalId = Field(alias="customerId")
    request_text: str = Field(alias="requestText", min_length=1, max_length=2000)
    status: Literal["QUEUED", "RUNNING", "WAITING_CUSTOMER", "WAITING_APPROVAL"]
    intent: Literal["WARRANTY", "REPAIR", "REFUND", "UNKNOWN"] | None = None
    last_event_seq: int = Field(default=0, alias="lastEventSeq", ge=0)


class JavaErrorResponse(BaseModel):
    code: str = Field(pattern=r"^[A-Z][A-Z0-9_]{0,63}$")
    retryable: bool
    trace_id: str = Field(alias="traceId")


class JavaOrderError(Exception):
    def __init__(
        self, code: str, message: str, *, status_code: int | None = None,
        trace_id: str | None = None, retryable: bool = False
    ) -> None:
        super().__init__(message)
        self.code = code
        self.status_code = status_code
        self.trace_id = trace_id
        self.retryable = retryable


def _java_http_error(response: httpx2.Response, trace_id: str, matching_json: bool) -> JavaOrderError:
    code = "JAVA_HTTP_ERROR"
    if matching_json:
        try:
            body = JavaErrorResponse.model_validate_json(response.content, strict=True)
        except ValidationError:
            pass
        else:
            if body.trace_id == trace_id and body.code in JAVA_ERROR_CODES:
                code = body.code
    return JavaOrderError(
        code, f"Java task request returned HTTP {response.status_code}.",
        status_code=response.status_code, trace_id=trace_id,
        retryable=response.status_code in RETRYABLE_HTTP_STATUSES,
    )


def query_order(
    client: httpx2.Client, *, order_no: str, task_id: UUID, service_token: str, traceparent: str
) -> OrderDetail:
    if (not order_no.strip() or len(order_no) > 32 or order_no in {".", ".."}
            or not order_no.isprintable() or "/" in order_no or "\\" in order_no):
        raise JavaOrderError("INVALID_ORDER_NUMBER", "Provide a valid order number of 1–32 characters.")
    response, trace_id = _get_task_json(
        client, f"/internal/v1/orders/{quote(order_no, safe='')}", task_id, service_token, traceparent
    )
    try:
        order = OrderDetail.model_validate_json(response.content, strict=True)
    except ValidationError:
        raise JavaOrderError("JAVA_INVALID_RESPONSE", "The order response does not match the contract.",
                             trace_id=trace_id) from None
    if order.order_no.casefold() != order_no.casefold():
        raise JavaOrderError("JAVA_INVALID_RESPONSE", "Java returned a different order number.", trace_id=trace_id)
    return order


def fetch_task_context(client: httpx2.Client, *, task_id: UUID, service_token: str, traceparent: str) -> TaskContext:
    response, trace_id = _get_task_json(
        client, f"/internal/v1/agent/tasks/{task_id}/context", task_id, service_token, traceparent
    )
    try:
        context = TaskContext.model_validate_json(response.content, strict=True)
    except ValidationError:
        raise JavaOrderError("JAVA_INVALID_RESPONSE", "The task context does not match the contract.",
                             trace_id=trace_id) from None
    if context.task_id != task_id:
        raise JavaOrderError("JAVA_INVALID_RESPONSE", "Java returned a different task ID.", trace_id=trace_id)
    return context


def _get_task_json(
    client: httpx2.Client, path: str, task_id: UUID, service_token: str, traceparent: str,
    *, body: dict | None = None, key: str | None = None, statuses: tuple[int, ...] = (200,),
) -> tuple[httpx2.Response, str]:
    if not BEARER_TOKEN.fullmatch(service_token):
        raise JavaOrderError("INVALID_SERVICE_TOKEN", "Provide a valid service bearer token.")
    if not isinstance(task_id, UUID):
        raise JavaOrderError("INVALID_TASK_ID", "Provide the task ID as a UUID.")

    trace = TRACEPARENT.fullmatch(traceparent)
    if trace is None or int(trace[1], 16) == 0 or int(trace[2], 16) == 0:
        raise JavaOrderError("INVALID_TRACE_CONTEXT", "Provide valid version 00 trace context.")
    trace_id = trace[1]

    headers = {"Authorization": f"Bearer {service_token}", "X-Task-Id": str(task_id), "traceparent": traceparent}
    if key is not None:
        headers["Idempotency-Key"] = key
    if body is not None and key is None:
        raise JavaOrderError("IDEMPOTENCY_KEY_REQUIRED", "A Java write requires an idempotency key.")
    method = "POST" if body is not None else "GET"
    active = current_traceparent()
    trace_scope = (span("java.http.client", kind=SpanKind.CLIENT, attributes={"http.request.method": method})
                   if active and active[3:35] == trace_id else nullcontext())
    try:
        with trace_scope as current:
            if current is not None:
                headers["traceparent"] = current_traceparent()
            response = client.request(method, path, headers=headers, json=body, timeout=ORDER_TIMEOUT, follow_redirects=False)
            if current is not None:
                current.set_attribute("http.response.status_code", response.status_code)
                if response.status_code >= 400:
                    current.set_status(StatusCode.ERROR)
    except httpx2.TimeoutException:
        raise JavaOrderError("JAVA_TIMEOUT", "Java task request timed out.",
                             trace_id=trace_id, retryable=True) from None
    except (httpx2.RemoteProtocolError, httpx2.DecodingError):
        raise JavaOrderError("JAVA_INVALID_RESPONSE", "Java sent an invalid HTTP response.", trace_id=trace_id) from None
    except httpx2.RequestError:
        raise JavaOrderError("JAVA_CONNECTION_FAILED", "Could not reach the Java service.", trace_id=trace_id) from None

    content_type = response.headers.get("content-type", "").split(";", 1)[0].strip().lower()
    matching_json = content_type == "application/json" and response.headers.get("X-Trace-Id") == trace_id
    if response.status_code not in statuses:
        raise _java_http_error(response, trace_id, matching_json)

    if not matching_json:
        raise JavaOrderError("JAVA_INVALID_RESPONSE", "Expected JSON and the matching trace ID.", trace_id=trace_id)
    return response, trace_id
