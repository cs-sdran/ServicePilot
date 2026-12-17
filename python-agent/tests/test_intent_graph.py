from functools import partial
from unittest.mock import Mock

import httpx2
import pytest
from pydantic import ValidationError

from app.intent import Intent, IntentRequest, IntentResult
from app.intent_graph import build_intent_graph
from app.intent_llm import IntentLlmError, classify_intent


@pytest.mark.parametrize(
    ("intent", "node", "next_step"),
    [
        (Intent.WARRANTY, "warranty", "CHECK_WARRANTY"),
        (Intent.REPAIR, "repair", "COLLECT_REPAIR_DETAILS"),
        (Intent.REFUND, "refund", "COLLECT_REFUND_DETAILS"),
        (Intent.UNKNOWN, "clarify", "ASK_FOR_CLARIFICATION"),
    ],
)
def test_routes_only_to_matching_node(intent, node, next_step):
    classifier = Mock(return_value=IntentResult(intent=intent))
    graph = build_intent_graph(classifier)

    updates = list(graph.stream({"message": "  我需要售后帮助  "}, stream_mode="updates"))

    assert updates == [{"identify_intent": {"intent": intent}}, {node: {"next_step": next_step}}]
    classifier.assert_called_once_with(IntentRequest(message="我需要售后帮助"))


def test_graph_returns_only_the_classification_and_next_step():
    def reply(request):
        return httpx2.Response(200, json={"choices": [
            {"finish_reason": "stop", "message": {"content": '{"intent":"REPAIR"}'}}
        ]})

    with httpx2.Client(base_url="https://model.example/v1", transport=httpx2.MockTransport(reply)) as client:
        graph = build_intent_graph(partial(classify_intent, client, "configured-model"))

        result = graph.invoke({"message": "电脑开不了机，想送修"})

    assert result == {"intent": Intent.REPAIR, "next_step": "COLLECT_REPAIR_DETAILS"}


def test_graph_rejects_blank_message_before_calling_classifier():
    classifier = Mock()
    graph = build_intent_graph(classifier)

    with pytest.raises(ValidationError):
        graph.invoke({"message": "  "})

    classifier.assert_not_called()


def test_graph_propagates_model_failure_before_routing():
    failure = IntentLlmError("LLM_TIMEOUT", "The model request timed out.")
    classifier = Mock(side_effect=failure)
    graph = build_intent_graph(classifier)

    with pytest.raises(IntentLlmError) as error:
        graph.invoke({"message": "我想退款"})

    assert error.value is failure
    classifier.assert_called_once()
