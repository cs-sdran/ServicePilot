from enum import StrEnum

from pydantic import BaseModel, ConfigDict, Field


class Intent(StrEnum):
    WARRANTY = "WARRANTY"
    REPAIR = "REPAIR"
    REFUND = "REFUND"
    UNKNOWN = "UNKNOWN"


class IntentRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)

    message: str = Field(min_length=1, max_length=2000)


class IntentResult(BaseModel):
    model_config = ConfigDict(extra="forbid")

    intent: Intent
