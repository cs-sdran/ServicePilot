import pytest
from pydantic import ValidationError

from app.intent import Intent, IntentRequest, IntentResult


@pytest.mark.parametrize("message", ["修", "修" * 2000])
def test_message_accepts_inclusive_length_boundaries_after_trimming(message):
    request = IntentRequest(message=f"  {message}\n")

    assert request.message == message


@pytest.mark.parametrize("message", ["", " \t\n", "修" * 2001, None, 123])
def test_message_rejects_invalid_input(message):
    with pytest.raises(ValidationError):
        IntentRequest.model_validate({"message": message})


@pytest.mark.parametrize("label", ["WARRANTY", "REPAIR", "REFUND", "UNKNOWN"])
def test_intent_result_accepts_and_serializes_contract_labels(label):
    result = IntentResult.model_validate({"intent": label})

    assert result.intent is Intent(label)
    assert result.model_dump(mode="json") == {"intent": label}


@pytest.mark.parametrize(
    "payload",
    [{}, {"intent": "DELETE_ORDER"}, {"intent": "REFUND", "approved": True}],
)
def test_intent_result_rejects_invalid_model_output(payload):
    with pytest.raises(ValidationError):
        IntentResult.model_validate(payload)
