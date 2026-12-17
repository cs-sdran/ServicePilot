from typing import TypedDict
from uuid import NAMESPACE_URL, UUID, uuid5

from langgraph.checkpoint.sqlite import SqliteSaver
from langgraph.graph import END, START, StateGraph
from langgraph.types import Command, interrupt

from app.java_orders import JavaOrderError
from app.telemetry import observe_node
from app.workflow_tools import WorkflowTools


class RefundState(TypedDict, total=False):
    input_id: str
    input_wait_id: str
    wait_id: str
    application_id: str
    application_no: str
    refund_status: str


class RefundWorkflow:
    def __init__(self, tools: WorkflowTools, saver: SqliteSaver):
        self.tools = tools
        self.config = {"configurable": {"thread_id": str(tools.task_id)}}
        graph = StateGraph(RefundState)
        graph.add_node("submit_refund", observe_node("submit_refund", self._submit))
        graph.add_node("wait_for_approval", observe_node("wait_for_approval", self._wait))
        graph.add_node("verify_refund_decision", observe_node("verify_refund_decision", self._verify))
        graph.add_edge(START, "submit_refund")
        graph.add_edge("submit_refund", "wait_for_approval")
        graph.add_edge("wait_for_approval", "verify_refund_decision")
        graph.add_edge("verify_refund_decision", END)
        self.graph = graph.compile(checkpointer=saver)

    def begin(self, input_id: UUID, input_wait_id: UUID) -> dict:
        state = self.graph.get_state(self.config)
        if not state.values:
            initial = {
                "input_id": str(input_id), "input_wait_id": str(input_wait_id),
                "wait_id": str(uuid5(NAMESPACE_URL, f"servicepilot:{self.tools.task_id}:refund-approval")),
            }
            self.graph.invoke(initial, self.config, durability="sync")
        elif state.values.get("input_id") != str(input_id) or state.values.get("input_wait_id") != str(input_wait_id):
            raise ValueError("Refund checkpoint belongs to a different customer input")
        elif not state.interrupts and state.next:
            self.graph.invoke(None, self.config, durability="sync")
        state = self.graph.get_state(self.config)
        if not state.interrupts:
            raise ValueError("Refund graph did not stop for approval")
        return state.interrupts[0].value

    def resume(self, wait_id: UUID, application_id: str) -> dict:
        state = self.graph.get_state(self.config)
        if not state.values:
            raise JavaOrderError("REFUND_CHECKPOINT_UNAVAILABLE", "Refund checkpoint is unavailable.", retryable=True)
        if state.values.get("wait_id") != str(wait_id) or state.values.get("application_id") != application_id:
            raise ValueError("Approval resume does not match the checkpoint")
        if state.interrupts:
            saved = state.interrupts[0]
            self.graph.invoke(Command(resume={saved.id: application_id}), self.config, durability="sync")
        elif state.next:
            self.graph.invoke(None, self.config, durability="sync")
        result = self.graph.get_state(self.config).values
        return {"outcome": "REFUND_DECIDED", "message": "已核对退款审批结果", "flags": [],
                "refs": {"applicationNo": result["application_no"], "refundStatus": result["refund_status"]}}

    def _submit(self, state: RefundState) -> RefundState:
        submitted = self.tools.resume_input(UUID(state["input_id"]), UUID(state["input_wait_id"]))
        if submitted.input_kind != "REFUND_REASON":
            raise ValueError("Refund creation requires a customer reason")
        data = submitted.input
        result = self.tools.submit_refund(str(data["orderNo"]), str(data["orderItemId"]),
                                          str(data["reason"]), UUID(state["wait_id"]))
        return {"application_id": result.application_id, "application_no": result.application_no}

    @staticmethod
    def _wait(state: RefundState) -> RefundState:
        resumed_application = interrupt({
            "waitId": state["wait_id"], "applicationId": state["application_id"], "applicationNo": state["application_no"],
        })
        if resumed_application != state["application_id"]:
            raise ValueError("Unexpected application reference")
        return {}

    def _verify(self, state: RefundState) -> RefundState:
        application = self.tools.refund(state["application_id"])
        if (application.application_no != state["application_no"] or application.approval is None
                or application.status != application.approval.decision):
            raise JavaOrderError("REFUND_DECISION_NOT_VERIFIED", "Java has no matching decision for this application.",
                                 retryable=True)
        return {"refund_status": application.status}
