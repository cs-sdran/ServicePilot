import json

import httpx2
import pytest
from fastapi.testclient import TestClient

from app.main import app

ROUTE_PATH = "/dev/v1/intent/route"


@pytest.fixture
def configure_model(monkeypatch):
    def configure(handler):
        model_client = httpx2.Client(
            base_url="https://model.example/v1", transport=httpx2.MockTransport(handler)
        )
        monkeypatch.setattr("app.main.open_configured_model", lambda: (model_client, "configured-model"))
        return model_client

    return configure


def model_reply(content):
    return httpx2.Response(200, json={"choices": [
        {"finish_reason": "stop", "message": {"content": content}}
    ]})


@pytest.mark.parametrize(
    ("intent", "step"),
    [
        ("WARRANTY", "CHECK_WARRANTY"),
        ("REPAIR", "COLLECT_REPAIR_DETAILS"),
        ("REFUND", "COLLECT_REFUND_DETAILS"),
        ("UNKNOWN", "ASK_FOR_CLARIFICATION"),
    ],
)
def test_endpoint_routes_valid_messages(configure_model, intent, step):
    def handler(request):
        payload = json.loads(request.content)
        assert payload["messages"][1]["content"] == "售后问题"
        return model_reply(json.dumps({"intent": intent}))

    model_client = configure_model(handler)
    with TestClient(app) as client:
        response = client.post(ROUTE_PATH, json={"message": "  售后问题  "})
        assert not model_client.is_closed

    assert response.status_code == 200
    assert response.json() == {"intent": intent, "nextStep": step}
    assert model_client.is_closed


@pytest.mark.parametrize("body", [{}, {"message": "  "}, {"message": "修", "orderId": "123"}])
def test_invalid_request_is_rejected_before_model_call(configure_model, body):
    def handler(request):
        pytest.fail("An invalid request must not reach the model")

    configure_model(handler)
    with TestClient(app) as client:
        response = client.post(ROUTE_PATH, json=body)

    assert response.status_code == 422


def test_missing_model_configuration_only_affects_intent_endpoint(monkeypatch):
    monkeypatch.delenv("SERVICEPILOT_LLM_API_KEY", raising=False)

    with TestClient(app) as client:
        health = client.get("/health")
        response = client.post(ROUTE_PATH, json={"message": "我想退款"})

    assert health.status_code == 200
    assert health.json() == {"status": "UP"}
    assert response.status_code == 503
    assert response.json()["detail"]["code"] == "LLM_CONFIG_ERROR"


def test_model_timeout_uses_gateway_timeout(configure_model):
    def handler(request):
        raise httpx2.ReadTimeout("upstream timeout details", request=request)

    configure_model(handler)
    with TestClient(app) as client:
        response = client.post(ROUTE_PATH, json={"message": "我想退款"})

    assert response.status_code == 504
    assert response.json()["detail"]["code"] == "LLM_TIMEOUT"
    assert "upstream timeout details" not in response.text


def test_invalid_model_result_uses_bad_gateway(configure_model):
    configure_model(lambda request: model_reply('{"intent":"invalid-provider-value"}'))

    with TestClient(app) as client:
        response = client.post(ROUTE_PATH, json={"message": "我想退款"})

    assert response.status_code == 502
    assert response.json()["detail"]["code"] == "LLM_INVALID_OUTPUT"
    assert "invalid-provider-value" not in response.text
