import json
from types import SimpleNamespace
from unittest.mock import Mock

import httpx2
import pytest
from fastapi.testclient import TestClient

from app.agent_workflow import build_workflow
from app.dialogue import Assistant
from app.fault_analysis import render, summarize
from app.intent import Intent
from app.knowledge_chunks import chunk_documents
from app.knowledge_corpus import load_corpus
from app.knowledge_retrieval import KnowledgeRetriever, SearchFilters, SearchHit
from app.main import app


def provider(*values):
    responses = iter(values)

    def reply(request):
        payload = json.loads(request.content)
        assert payload["response_format"]["json_schema"]["strict"]
        assert "SP2025120901" not in request.content.decode()
        value = next(responses)
        if value == "timeout":
            raise httpx2.ReadTimeout("late", request=request)
        return httpx2.Response(200, json={"choices": [
            {"finish_reason": "stop", "message": {"content": json.dumps(value)}}
        ]})
    return httpx2.Client(base_url="https://example.test", transport=httpx2.MockTransport(reply))


@pytest.mark.parametrize("bad", ["timeout", {"intent": "REFUND", "approved": True}, {"intent": "WRITE"}])
def test_invalid_or_unavailable_uses_rules(bad):
    with provider(bad) as client:
        agent = Assistant(client, "test")
        assert agent("查询保修 SP2025120901") == Intent.WARRANTY
        assert agent.fallbacks == 1


def test_deepseek_json_mode_keeps_local_validation():
    def reply(request):
        payload = json.loads(request.content)
        assert payload["response_format"] == {"type": "json_object"}
        assert "JSON Schema" in payload["messages"][0]["content"]
        return httpx2.Response(200, json={"choices": [
            {"finish_reason": "stop", "message": {"content": '{"intent":"REFUND","approved":true}'}}
        ]})

    with httpx2.Client(base_url="https://api.deepseek.com", transport=httpx2.MockTransport(reply)) as client:
        agent = Assistant(client, "deepseek-flash")
        assert agent("查询保修") == Intent.WARRANTY
        assert agent.fallbacks == 1


def test_valid_unknown_and_nonliteral_intent():
    with provider({"intent": "UNKNOWN"}, {"intent": "WARRANTY"}) as client:
        agent = Assistant(client, "test")
        assert agent("维修") == Intent.UNKNOWN
        assert agent("这台电脑保障期还有多久") == Intent.WARRANTY
        assert agent.fallbacks == 0


def test_preflight_follow_up(monkeypatch):
    monkeypatch.delenv("SERVICEPILOT_LLM_API_KEY", raising=False)
    with TestClient(app) as api, provider({"intent": "UNKNOWN"}, {"slot": "service"}, {"intent": "REFUND"}) as client:
        app.state.assistant = Assistant(client, "test")
        turns = [{"message": "维修还是退款呢"}]
        route = "/dev/v1/intent/clarify"
        assert "退货退款" in api.post(route, json={"turns": turns}).json()["question"]
        turns.append({"message": "申请退款"})
        result = api.post(route, json={"turns": turns}).json()
        assert result == {"question": None, "intent": "REFUND", "message": "申请退款"}


@pytest.mark.parametrize("slot,first", [("fault", "FAULT_DETAILS"), ("device", "ORDER_INFO"), ("timeout", "ORDER_INFO")])
def test_slot_choice_and_resume(slot, first):
    tools = Mock(command_id="cmd")
    with provider({"intent": "REPAIR"}, {"slot": slot} if slot != "timeout" else slot) as client:
        graph = build_workflow(tools, Mock(), Assistant(client, "test"))
        state = {"message": "申请维修", "history": []}
        assert graph.invoke(state)["wait"]["kind"] == first
        if slot == "fault":
            state.update(intent=Intent.REPAIR, history=[SimpleNamespace(
                input_kind="FAULT_DETAILS", input={"faultDescription": "无法开机"})])
            assert graph.invoke(state)["wait"]["data"] == {"requiredFields": ["orderNo"]}
        tools.draft.assert_not_called()
        tools.create_ticket.assert_not_called()


def test_rerank_preserves_rrf_and_filters():
    chunks = chunk_documents(load_corpus())
    rank = Mock(side_effect=lambda q, docs: list(range(len(docs))))
    index = KnowledgeRetriever(chunks, reranker=rank)
    ids = [c.id for c in chunks if c.source.models == ("DEMO-14",) and c.source.kind == "case"][:3]
    index.dense = Mock()
    index.dense.search.return_value = [(key, 1) for key in ids]
    filters = SearchFilters(kind="case", model="DEMO-14")
    result = index.rankings("无法开机", ("rrf", "rerank"), filters=filters, top_k=12)
    assert result["rrf"][0].chunk == result["rerank"][-1].chunk
    assert all(filters.allows(hit.chunk) for hit in result["rerank"])
    assert index.rankings("?", ("rerank",))["rerank"] == []
    rank.assert_called_once()


def test_multiple_citations_and_insufficient_evidence():
    chunks = chunk_documents(load_corpus())
    hits = [SearchHit(c, 1) for c in chunks if c.source.models == ("DEMO-14",) and c.source.kind == "case"]
    findings = summarize("按电源键无响应", hits, chunks)
    assert len(findings) == 1
    assert len(findings[0].references) == 2
    assert "供电" in render(findings) and "基础排查" in render(findings)
    assert "证据不足" in render(summarize("笔记本摄像头模糊", hits, chunks))
    assert "证据不足" in render(summarize("无法开机", [], chunks))
