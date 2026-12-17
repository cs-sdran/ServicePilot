from collections.abc import Callable
from typing import Literal, NotRequired, TypedDict

from langgraph.graph import END, START, StateGraph
from langgraph.graph.state import CompiledStateGraph

from app.intent import Intent, IntentRequest, IntentResult

NextStep = Literal["CHECK_WARRANTY", "COLLECT_REPAIR_DETAILS", "COLLECT_REFUND_DETAILS", "ASK_FOR_CLARIFICATION"]


class IntentGraphInput(TypedDict):
    message: str


class IntentGraphState(IntentGraphInput):
    intent: NotRequired[Intent]
    next_step: NotRequired[NextStep]


class IntentGraphOutput(TypedDict):
    intent: Intent
    next_step: NextStep


def warranty(state: IntentGraphState) -> dict[str, NextStep]:
    return {"next_step": "CHECK_WARRANTY"}


def repair(state: IntentGraphState) -> dict[str, NextStep]:
    return {"next_step": "COLLECT_REPAIR_DETAILS"}


def refund(state: IntentGraphState) -> dict[str, NextStep]:
    return {"next_step": "COLLECT_REFUND_DETAILS"}


def clarify(state: IntentGraphState) -> dict[str, NextStep]:
    return {"next_step": "ASK_FOR_CLARIFICATION"}


def route_intent(state: IntentGraphState) -> Intent:
    return state["intent"]


def build_intent_graph(classifier: Callable[[IntentRequest], IntentResult]) -> CompiledStateGraph:
    def identify_intent(state: IntentGraphInput) -> dict[str, Intent]:
        request = IntentRequest(message=state["message"])
        return {"intent": classifier(request).intent}

    graph = StateGraph(IntentGraphState, input_schema=IntentGraphInput, output_schema=IntentGraphOutput)
    graph.add_node("identify_intent", identify_intent)
    graph.add_node("warranty", warranty)
    graph.add_node("repair", repair)
    graph.add_node("refund", refund)
    graph.add_node("clarify", clarify)
    graph.add_edge(START, "identify_intent")
    graph.add_conditional_edges("identify_intent", route_intent, {
        Intent.WARRANTY: "warranty",
        Intent.REPAIR: "repair",
        Intent.REFUND: "refund",
        Intent.UNKNOWN: "clarify",
    })
    for node in ("warranty", "repair", "refund", "clarify"):
        graph.add_edge(node, END)
    return graph.compile()
