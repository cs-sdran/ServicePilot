import json

import httpx2
import pytest

from app.intent import Intent, IntentRequest, IntentResult
from app.intent_llm import IntentLlmError, classify_intent, configured_base_url


def completion_response(content, *, finish_reason="stop", refusal=None):
    choice = {
        "finish_reason": finish_reason,
        "message": {"role": "assistant", "content": content, "refusal": refusal},
    }
    return httpx2.Response(200, json={"choices": [choice]})


@pytest.mark.parametrize(
    ("message", "expected"),
    [
        ("这台电脑还在保修期吗？", Intent.WARRANTY),
        ("电脑开不了机，想送修。", Intent.REPAIR),
        ("这台电脑可以退款吗？", Intent.REFUND),
        ("你们好。", Intent.UNKNOWN),
    ],
)
def test_sends_structured_output_request_and_validates_reply(message, expected):
    def handler(request):
        assert request.method == "POST"
        assert request.url == httpx2.URL("https://model.example/v1/chat/completions")
        payload = json.loads(request.content)
        assert payload["model"] == "configured-model"
        assert payload["messages"][0]["role"] == "system"
        assert payload["messages"][1] == {"role": "user", "content": message}
        assert payload["response_format"] == {
            "type": "json_schema",
            "json_schema": {
                "name": "servicepilot_intent",
                "strict": True,
                "schema": IntentResult.model_json_schema(),
            },
        }
        return completion_response(json.dumps({"intent": expected.value}))

    with httpx2.Client(base_url="https://model.example/v1", transport=httpx2.MockTransport(handler)) as client:
        result = classify_intent(client, "configured-model", IntentRequest(message=message))

    assert result.intent is expected


@pytest.mark.parametrize(
    ("response", "code"),
    [
        (httpx2.Response(401, text="vendor detail"), "LLM_HTTP_ERROR"),
        (httpx2.Response(200, text="invalid JSON"), "LLM_INVALID_RESPONSE"),
        (httpx2.Response(200, json={"choices": []}), "LLM_INVALID_RESPONSE"),
        (completion_response(None, refusal="vendor refusal"), "LLM_REFUSED"),
        (completion_response(None, finish_reason="content_filter"), "LLM_REFUSED"),
        (completion_response('{"intent":"REPAIR"}', finish_reason="length"), "LLM_INCOMPLETE"),
        (completion_response(None), "LLM_INVALID_OUTPUT"),
        (completion_response("not JSON"), "LLM_INVALID_OUTPUT"),
        (completion_response('{"intent":"DELETE_ORDER"}'), "LLM_INVALID_OUTPUT"),
    ],
)
def test_rejects_invalid_or_unsuccessful_model_responses(response, code):
    with httpx2.Client(
        base_url="https://model.example/v1", transport=httpx2.MockTransport(lambda request: response)
    ) as client, pytest.raises(IntentLlmError) as error:
        classify_intent(client, "configured-model", IntentRequest(message="我想退款"))

    assert error.value.code == code
    assert "vendor" not in str(error.value)


@pytest.mark.parametrize(
    ("transport_error", "code"),
    [(httpx2.ReadTimeout, "LLM_TIMEOUT"), (httpx2.ConnectError, "LLM_REQUEST_FAILED")],
)
def test_translates_transport_errors(transport_error, code):
    def handler(request):
        raise transport_error("transport details", request=request)

    with httpx2.Client(
        base_url="https://model.example/v1", transport=httpx2.MockTransport(handler)
    ) as client, pytest.raises(IntentLlmError) as error:
        classify_intent(client, "configured-model", IntentRequest(message="我想退款"))

    assert error.value.code == code


@pytest.mark.parametrize(
    "url",
    ["http://model.example/v1", "https://user:password@model.example/v1", "https://model.example/v1?key=value"],
)
def test_configuration_rejects_unsafe_model_urls(url):
    with pytest.raises(IntentLlmError) as error:
        configured_base_url(url)

    assert error.value.code == "LLM_CONFIG_ERROR"


@pytest.mark.parametrize("url", ["https://model.example/v1", "http://127.0.0.1:9000/v1"])
def test_configuration_accepts_https_or_loopback_http(url):
    assert configured_base_url(url) == httpx2.URL(url)
