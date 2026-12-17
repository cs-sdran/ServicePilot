from dataclasses import dataclass
from datetime import date
from typing import Literal
from urllib.parse import quote
from uuid import UUID

import httpx2
from pydantic import AwareDatetime, BaseModel, Field, ValidationError

from app.java_orders import DecimalId, JavaOrderError, OrderDetail, OrderDevice, _get_task_json, fetch_task_context, query_order


class WarrantyRule(BaseModel):
    version: int = Field(ge=1)
    term_months: int = Field(alias="termMonths", ge=0)
    source_ref: str = Field(alias="sourceRef")


class WarrantyResult(BaseModel):
    order_item_id: DecimalId = Field(alias="orderItemId")
    status: Literal["IN_WARRANTY", "OUT_OF_WARRANTY", "UNDETERMINED"]
    signed_on: date | None = Field(alias="signedOn")
    expires_on: date | None = Field(alias="expiresOn")
    evaluated_on: date = Field(alias="evaluatedOn")
    rule: WarrantyRule | None
    reason_code: str | None = Field(alias="reasonCode")


class InputRecord(BaseModel):
    input_kind: Literal["ORDER_INFO", "REPAIR_DEVICE", "FAULT_DETAILS", "REPAIR_CONFIRMATION", "REFUND_REASON"] = Field(alias="inputKind")
    input: dict[str, str | int]


class ResumeInput(InputRecord):
    input_id: UUID = Field(alias="inputId")
    wait_id: UUID = Field(alias="waitId")
    history: list[InputRecord] = Field(min_length=1)


class RepairDraft(BaseModel):
    confirmation_id: UUID = Field(alias="confirmationId")
    order_item_id: DecimalId = Field(alias="orderItemId")
    draft_version: int = Field(alias="draftVersion", ge=1)
    device: OrderDevice
    status: Literal["PENDING"]


class RepairTicket(BaseModel):
    ticket_id: DecimalId = Field(alias="ticketId")
    ticket_no: str = Field(alias="ticketNo", pattern=r"^REP-[0-9A-F]{28}$")
    device_instance_id: DecimalId = Field(alias="deviceInstanceId")
    status: Literal["OPEN", "IN_PROGRESS", "RESOLVED", "CLOSED"]
    created_at: AwareDatetime = Field(alias="createdAt")


class RefundApproval(BaseModel):
    approver_id: DecimalId = Field(alias="approverUserId")
    decision: Literal["APPROVED", "REJECTED"]
    decided_at: AwareDatetime = Field(alias="decidedAt")


class RefundApplication(BaseModel):
    application_id: DecimalId = Field(alias="applicationId")
    application_no: str = Field(alias="applicationNo", pattern=r"^REF-[0-9A-F]{28}$")
    order_item_id: DecimalId = Field(alias="orderItemId")
    requested_quantity: int = Field(alias="requestedQuantity", ge=1, le=65535)
    status: Literal["PENDING_APPROVAL", "APPROVED", "REJECTED"]
    approval: RefundApproval | None


@dataclass(frozen=True)
class WorkflowTools:
    client: httpx2.Client
    task_id: UUID
    token: str
    traceparent: str
    command_id: UUID

    def context(self):
        return fetch_task_context(self.client, task_id=self.task_id, service_token=self.token, traceparent=self.traceparent)

    def order(self, order_no: str) -> OrderDetail:
        return query_order(self.client, order_no=order_no, task_id=self.task_id,
                           service_token=self.token, traceparent=self.traceparent)

    def warranty(self, order_no: str, item_id: str) -> WarrantyResult:
        path = f"/internal/v1/orders/{quote(order_no, safe='')}/items/{quote(item_id, safe='')}/warranty"
        result = self._request(WarrantyResult, path)
        if result.order_item_id != item_id:
            raise JavaOrderError("JAVA_INVALID_RESPONSE", "Warranty result belongs to a different item.")
        return result

    def resume_input(self, input_id: UUID, wait_id: UUID) -> ResumeInput:
        result = self._request(ResumeInput, f"/internal/v1/agent/tasks/{self.task_id}/inputs/{input_id}")
        if result.input_id != input_id or result.wait_id != wait_id:
            raise JavaOrderError("JAVA_INVALID_RESPONSE", "Java returned a different task input.")
        return result

    def draft(self, order_no: str, item_id: str, device_id: str, fault: str, recommendation: str) -> RepairDraft:
        result = self._request(RepairDraft, f"/internal/v1/agent/tasks/{self.task_id}/repair-confirmations",
                               body={"orderNo": order_no, "orderItemId": item_id, "deviceInstanceId": device_id,
                                     "faultSummary": fault, "recommendation": recommendation},
                               key=f"draft-{self.command_id}", statuses=(201,))
        if result.order_item_id != item_id or result.device.device_instance_id != device_id:
            raise JavaOrderError("JAVA_INVALID_RESPONSE", "The draft references a different device or order item.")
        return result

    def create_ticket(self, confirmation: UUID, version: int) -> RepairTicket:
        return self._request(RepairTicket, "/internal/v1/repair-tickets",
                             body={"confirmationId": str(confirmation), "draftVersion": version},
                             key=f"ticket-{confirmation}", statuses=(200, 201))

    def verify_ticket(self, ticket: RepairTicket) -> RepairTicket:
        result = self._request(RepairTicket, f"/internal/v1/repair-tickets/{ticket.ticket_no}")
        if (result.ticket_id, result.ticket_no, result.device_instance_id) != (
            ticket.ticket_id, ticket.ticket_no, ticket.device_instance_id
        ):
            raise JavaOrderError("JAVA_INVALID_RESPONSE", "The stored repair ticket does not match the receipt.")
        return result

    def submit_refund(self, order_no: str, item: str, reason: str, wait_id: UUID) -> RefundApplication:
        result = self._request(RefundApplication, "/internal/v1/refund-applications",
                               body={"orderNo": order_no, "orderItemId": item, "reason": reason, "waitId": str(wait_id)},
                               key=f"refund-{self.task_id}", statuses=(201,))
        if result.order_item_id != item or result.status != "PENDING_APPROVAL" or result.approval is not None:
            raise JavaOrderError("JAVA_INVALID_RESPONSE", "The refund application receipt does not match the order item.")
        return result

    def refund(self, application_id: str) -> RefundApplication:
        result = self._request(RefundApplication, f"/internal/v1/refund-applications/{quote(application_id, safe='')}")
        if result.application_id != application_id:
            raise JavaOrderError("JAVA_INVALID_RESPONSE", "Java returned a different refund application.")
        return result

    def _request[T: BaseModel](
        self, model: type[T], path: str, *, body: dict | None = None, key: str | None = None,
        statuses: tuple[int, ...] = (200,),
    ) -> T:
        response, trace_id = _get_task_json(self.client, path, self.task_id, self.token, self.traceparent,
                                            body=body, key=key, statuses=statuses)
        try:
            return model.model_validate_json(response.content, strict=True)
        except ValidationError:
            raise JavaOrderError("JAVA_INVALID_RESPONSE", "The Java workflow response does not match its contract.",
                                 trace_id=trace_id) from None
