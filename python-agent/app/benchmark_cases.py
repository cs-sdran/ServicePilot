from collections.abc import Sequence
from pathlib import Path
from typing import Literal

from pydantic import AliasChoices, BaseModel, ConfigDict, Field, TypeAdapter, model_validator

from app.intent import Intent, IntentRequest

CASES_PATH = Path(__file__).resolve().parents[1] / "evaluation" / "agent_cases.json"


class ToolCall(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)

    name: Literal["order", "warranty", "draft", "ticket_create", "ticket_verify", "refund_create", "refund_verify"]
    status: int = Field(ge=100, le=599)
    args: dict[Literal["orderNo", "orderItemId", "deviceInstanceId"], str] = Field(default_factory=dict)


class Action(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)

    kind: Literal["ORDER_INFO", "REPAIR_DEVICE", "FAULT_DETAILS", "REPAIR_CONFIRMATION", "REFUND_REASON", "REFUND_APPROVAL"]
    requiredField: Literal["orderNo", "orderItemId"] | None = None
    input: dict[str, str]
    rejectCode: Literal["RESOURCE_NOT_FOUND"] | None = None

    @model_validator(mode="after")
    def validate_action(self):
        if self.rejectCode and self.kind != "ORDER_INFO":
            raise ValueError("Unexpected rejection kind")
        fields = {
            "ORDER_INFO": {self.requiredField},
            "REPAIR_DEVICE": {"deviceInstanceId"},
            "FAULT_DETAILS": {"faultDescription"},
            "REPAIR_CONFIRMATION": {"decision"},
            "REFUND_REASON": {"reason"},
            "REFUND_APPROVAL": {"decision", "reason"},
        }
        if (self.kind == "ORDER_INFO") != (self.requiredField is not None) or set(self.input) != fields[self.kind]:
            raise ValueError("Unexpected action fields")
        if not all(value.strip() for value in self.input.values()):
            raise ValueError("Action values must be non-empty")
        if self.kind == "REPAIR_CONFIRMATION" and self.input["decision"] not in {"CONFIRMED", "DECLINED"}:
            raise ValueError("Invalid repair decision")
        if self.kind == "REFUND_APPROVAL" and self.input["decision"] not in {"APPROVED", "REJECTED"}:
            raise ValueError("Invalid approval decision")
        return self


class PolicyRef(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)
    sourceRef: str
    version: int = Field(ge=1)


class Expected(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)

    status: Literal["SUCCEEDED", "FAILED", "WAITING_CUSTOMER"]
    outcome: Literal["WARRANTY_RESULT", "TICKET_CREATED", "REFUND_DECIDED", "NO_ACTION"] | None = None
    reasonCode: str | None = None
    waitKind: str | None = None
    requiredField: str | None = None
    warrantyStatus: Literal["IN_WARRANTY", "OUT_OF_WARRANTY", "UNDETERMINED"] | None = None
    expiresOn: str | None = None
    policyRefs: list[PolicyRef] | None = None
    flags: list[str] | None = None
    ticketStatus: Literal["OPEN"] | None = None
    hasTicket: bool | None = None
    draftCitation: str | None = None
    refundStatus: Literal["APPROVED", "REJECTED"] | None = None
    approvalStatus: Literal["APPROVED", "REJECTED"] | None = None
    requestedQuantity: int | None = Field(default=None, ge=1)

    @model_validator(mode="after")
    def validate_goal(self):
        if self.status == "SUCCEEDED" and self.outcome is None:
            raise ValueError("Successful outcomes require an expected outcome")
        if self.status == "FAILED" and self.reasonCode is None:
            raise ValueError("Failed outcomes require an expected reason")
        if self.status == "WAITING_CUSTOMER" and self.waitKind is None:
            raise ValueError("Waiting outcomes require an expected wait kind")
        return self


class IntentBenchmarkCase(IntentRequest):
    id: str = Field(pattern=r"^[A-Z][A-Z0-9_-]{1,24}$")
    intent: Intent


class BenchmarkCase(IntentBenchmarkCase):
    category: str | None = Field(default=None, min_length=1)
    id: str = Field(pattern=r"^B[0-9]{2,}$", validation_alias=AliasChoices("id", "case_id"))
    group: Literal["warranty", "repair", "refund", "intent", "safety"]
    steps: list[Action]
    expected: Expected
    tools: list[ToolCall]
    noWrites: bool = False


def load_cases(dataset: bytes) -> list[BenchmarkCase]:
    cases = TypeAdapter(list[BenchmarkCase]).validate_json(dataset)
    require_unique(cases)
    return cases


def load_intent_cases(dataset: bytes) -> list[IntentBenchmarkCase]:
    cases = TypeAdapter(list[IntentBenchmarkCase]).validate_json(dataset)
    require_unique(cases)
    return cases


def require_unique(cases: Sequence[IntentBenchmarkCase]) -> None:
    if not cases or len({case.id for case in cases}) != len(cases):
        raise ValueError("Benchmark case IDs must be unique and non-empty")
    if len({case.message for case in cases}) != len(cases):
        raise ValueError("Benchmark prompts must be unique")
