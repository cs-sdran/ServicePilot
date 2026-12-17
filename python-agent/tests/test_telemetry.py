import json
from decimal import Decimal
from pathlib import Path

import httpx2
import pytest
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor

from app import telemetry
from app.agent_workflow import classify_baseline_request, classify_demo_request
from app.intent import IntentRequest
from app.intent_llm import IntentLlmError, classify_intent
from app.trace_review import parse_rates, read_trace, summarize

TRACE = "4bf92f3577b34da6a3ce929d0e0e4736"
PARENT = f"00-{TRACE}-00f067aa0ba902b7-01"


@pytest.fixture
def span_file(tmp_path, monkeypatch):
    path = tmp_path / "python.spans.jsonl"
    provider = TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(telemetry.JsonlExporter(path)))
    monkeypatch.setattr(telemetry, "_tracer", lambda: provider.get_tracer("test"))
    try:
        yield path
    finally:
        provider.shutdown()


def test_trace_links_model_node_and_command_without_exporting_input(span_file):
    response = httpx2.Response(200, json={
        "choices": [{"finish_reason": "stop", "message": {"content": '{"intent":"UNKNOWN"}'}}],
        "usage": {"prompt_tokens": 120, "completion_tokens": 30, "total_tokens": 150},
    })
    with (httpx2.Client(base_url="http://127.0.0.1:8000/v1", transport=httpx2.MockTransport(lambda _: response)) as client,
          telemetry.observe_command("demo-task", PARENT) as nodes):
        classify = telemetry.observe_node("identify_intent", classify_intent)
        classify(client, "metered-demo", IntentRequest(message="请处理 密码:must-not-leak"))
        assert nodes["identify_intent"].usage == {"inputTokens": 120, "outputTokens": 30, "totalTokens": 150}
    spans = read_trace(TRACE, [span_file])
    assert [row["name"] for row in spans] == ["agent.command.consume", "agent.node.identify_intent", "llm.classify"]
    assert [row["parentSpanId"] for row in spans] == ["00f067aa0ba902b7", spans[0]["spanId"], spans[1]["spanId"]]
    assert all(row["durationMs"] >= 0 for row in spans)
    assert "must-not-leak" not in span_file.read_text(encoding="utf-8")
    assert summarize(spans, {})["models"]["metered-demo"]["estimatedUsd"] is None
    report = summarize(spans, parse_rates([["metered-demo", "1.25", "3.75"]]))
    assert Decimal(report["models"]["metered-demo"]["estimatedUsd"]) == Decimal("0.0002625")


def test_missing_or_impossible_usage_stays_unmeasured(span_file):
    def provider(_request):
        return httpx2.Response(200, json={"choices": [{"finish_reason": "stop", "message": {"content": '{"intent":"REPAIR"}'}}],
                                        "usage": {"prompt_tokens": 5, "completion_tokens": 4, "total_tokens": 1}})

    with (httpx2.Client(base_url="http://127.0.0.1:8000/v1", transport=httpx2.MockTransport(provider)) as client,
          telemetry.observe_command("demo-task", PARENT)):
        assert classify_intent(client, "metered-demo", IntentRequest(message="维修")).intent == "REPAIR"
    summary = summarize(read_trace(TRACE, [span_file]), parse_rates([["metered-demo", "1", "2"]]))
    assert summary["models"]["metered-demo"]["callsWithUsage"] == 0
    assert summary["models"]["metered-demo"]["estimatedUsd"] is None


def test_billable_invalid_model_output_is_measured_without_leaking_output(span_file):
    def provider(_request):
        return httpx2.Response(200, json={"choices": [{"finish_reason": "stop", "message": {"content": "secret vendor reply"}}],
                                        "usage": {"prompt_tokens": 5, "completion_tokens": 4, "total_tokens": 9}})

    with (httpx2.Client(base_url="http://127.0.0.1:8000/v1", transport=httpx2.MockTransport(provider)) as client,
          telemetry.observe_command("demo-task", PARENT) as nodes):
        with pytest.raises(IntentLlmError):
            telemetry.observe_node("identify_intent", classify_intent)(client, "metered-demo", IntentRequest(message="维修"))
        assert nodes["identify_intent"].failed is True
    spans = read_trace(TRACE, [span_file])
    assert spans[-1]["status"] == "ERROR"
    assert spans[-1]["attributes"]["gen_ai.usage.output_tokens"] == 4
    assert "secret vendor reply" not in span_file.read_text(encoding="utf-8")


@pytest.mark.parametrize("price", ["NaN", "Infinity", "-0.1"])
def test_cost_rejects_invalid_rates(price):
    with pytest.raises(ValueError):
        parse_rates([["model", price, "0.1"]])


def test_intent_optimization_leaves_explicit_and_ambiguous_intents_intact():
    path = Path(__file__).resolve().parents[1] / "evaluation" / "m10_intent_holdout.json"
    cases = json.loads(path.read_text(encoding="utf-8"))
    assert [case["id"] for case in cases if classify_baseline_request(case["message"]) != case["intent"]] == ["H01", "H02", "H03"]
    assert all(classify_demo_request(case["message"]) == case["intent"] for case in cases)


@pytest.mark.parametrize(("message", "expected"), [
    ("不需要办理退款，我是来问客服营业时间的。", "UNKNOWN"),
    ("先不申请维修，只想知道怎么退货。", "REFUND"),
    ("我之前遇到黑屏，现在已恢复。", "UNKNOWN"),
    ("昨天已经修好，今天复发了，需要报修。", "REPAIR"),
])
def test_demo_intent_respects_explicit_negation_and_recovery(message, expected):
    assert classify_demo_request(message) == expected
