import logging
import re
from collections.abc import Callable
from typing import TypedDict
from uuid import NAMESPACE_URL, UUID, uuid5

from langgraph.graph import END, START, StateGraph

from app.fault_analysis import render, summarize
from app.intent import Intent
from app.java_orders import OrderDetail, OrderItem, TaskContext
from app.knowledge_retrieval import KnowledgeRetriever, SearchFilters
from app.privacy import redact_dependency_text
from app.telemetry import observe_node
from app.workflow_tools import InputRecord, RepairTicket, WarrantyResult, WorkflowTools

ORDER_REFERENCE = re.compile(r"(?<![A-Za-z0-9_-])SP(?:-[0-9a-f]{29}|[0-9]{10})(?![A-Za-z0-9_-])", re.IGNORECASE)
ITEM_REFERENCE = re.compile(r"(?:订单项|明细)\s*[：:#]?\s*([1-9][0-9]{0,19})(?![0-9])")
DEVICE_REFERENCE = re.compile(r"(?:设备实例|设备)(?:编号|ID)?\s*[：:#]?\s*([1-9][0-9]{0,19})(?![0-9])", re.IGNORECASE)
FAULT_REFERENCE = re.compile(r"(?:故障(?:描述)?|现象)\s*[:：]\s*(.+)")
FAULT_WORDS = re.compile(r"开不了机|无法开机|无法启动|没反应|无响应|不亮|黑屏|断连|失灵|卡顿|没声音")
POWER_SILENCE = re.compile(r"(?:电源键|开机键)[^。；!?！？\n]{0,14}(?:一点动静(?:都)?没有|毫无动静|什么反应(?:也|都)?没有)")
POLICY_TERM = re.compile(r"保修期为自签收日起\s*\*{0,2}([0-9]{1,4})\s*个?月")
logger = logging.getLogger(__name__)


class WorkflowState(TypedDict, total=False):
    message: str
    history: list[InputRecord]
    intent: Intent
    order_no: str | None
    item_id: str | None
    device_id: str | None
    fault: str | None
    decision: dict[str, str | int]
    refund_input: dict[str, str | int]
    refund_ready: bool
    order: OrderDetail
    item: OrderItem
    warranty: WarrantyResult
    recommendation: str
    ticket: RepairTicket
    wait: dict
    result: dict
    bad_case: dict


def classify_baseline_request(message: str) -> Intent:
    matches = []
    if re.search(r"保修|质保", message):
        matches.append(Intent.WARRANTY)
    if re.search(r"维修|送修|报修", message):
        matches.append(Intent.REPAIR)
    if re.search(r"退款|退货", message):
        matches.append(Intent.REFUND)
    if len(matches) == 1:
        return matches[0]
    return Intent.REPAIR if not matches and FAULT_WORDS.search(message) else Intent.UNKNOWN


def classify_demo_request(message: str) -> Intent:
    requested = re.sub(
        r"不(?:需要|打算|想|用(?:给我)?|要(?:给我)?|再)?\s*(?:办理|申请)?\s*"
        r"(?:维修|送修|报修|退款|退货|(?:查询?|核对|确认)(?:保修|质保))",
        "", message,
    )
    intent = classify_baseline_request(requested)
    explicit = re.search(r"保修|质保|维修|送修|报修|退款|退货", requested)
    recovered = re.search(r"已恢复|恢复正常|已经修好", requested)
    if intent == Intent.REPAIR and not explicit and recovered:
        return Intent.UNKNOWN
    if intent == Intent.UNKNOWN and not explicit and not recovered and POWER_SILENCE.search(requested):
        return Intent.REPAIR
    return intent


def _single_reference(pattern: re.Pattern, message: str) -> str | None:
    matches = {match.upper() for match in pattern.findall(message)}
    return matches.pop() if len(matches) == 1 else None


def _initial_fault(message: str) -> str | None:
    explicit = FAULT_REFERENCE.search(message)
    if explicit:
        return explicit[1].strip()[:1000] or None
    return next((part.strip()[:1000] for part in re.split(r"[，,。！？\n]", message) if FAULT_WORDS.search(part)), None)


def collect_inputs(state: WorkflowState) -> WorkflowState:
    message = state["message"]
    values: WorkflowState = {
        "order_no": _single_reference(ORDER_REFERENCE, message),
        "item_id": _single_reference(ITEM_REFERENCE, message),
        "device_id": _single_reference(DEVICE_REFERENCE, message),
        "fault": _initial_fault(message),
        "decision": {},
    }
    for record in state["history"]:
        data = record.input
        if record.input_kind == "ORDER_INFO":
            if values["order_no"] != data["orderNo"]:
                values.update(item_id=None, device_id=None)
            values["order_no"] = str(data["orderNo"])
            if "orderItemId" in data:
                if values["item_id"] != data["orderItemId"]:
                    values["device_id"] = None
                values["item_id"] = str(data["orderItemId"])
        elif record.input_kind == "REPAIR_DEVICE":
            values["device_id"] = str(data["deviceInstanceId"])
        elif record.input_kind == "FAULT_DETAILS":
            values["fault"] = str(data["faultDescription"])
        elif record.input_kind == "REFUND_REASON":
            values["refund_input"] = data
        elif data["decision"] == "REQUEST_CHANGES":
            values.update(device_id=None, fault=None, decision={})
        else:
            values["decision"] = data
    return values


def no_action(reason: str, message: str) -> WorkflowState:
    return {"result": {"outcome": "NO_ACTION", "message": message, "flags": [], "refs": {"reasonCode": reason}}}


def build_workflow(tools: WorkflowTools, retrieve: Callable[[], KnowledgeRetriever], classifier: Callable[[str], Intent],
                   *, refunds_enabled: bool = False):
    def lookup(query: str, filters: SearchFilters):
        try:
            index = retrieve()
            method = "rerank" if getattr(index, "reranker", None) else "rrf"
            return index.rankings(query, (method,), top_k=12, filters=filters)[method], index
        except Exception as unavailable:
            # The knowledge index is optional for both paths. Java still owns all business outcomes.
            logger.warning("Knowledge lookup unavailable (%s) taskId=%s", type(unavailable).__name__, tools.task_id)
            return [], None

    def wait(kind: str, prompt: str, data: dict, ref: str | None = None) -> WorkflowState:
        wait_id = uuid5(NAMESPACE_URL, f"servicepilot:{tools.command_id}:wait")
        return {"wait": {"waitId": str(wait_id), "kind": kind, "prompt": prompt, "data": data, "ref": ref}}

    def identify(state: WorkflowState) -> WorkflowState:
        return {"intent": state.get("intent") or classifier(state["message"])}

    def missing(state, slot):
        # Only FAULT_DETAILS can legally precede an order or device selection.
        choose = getattr(classifier, "choose", None)
        if choose and state["intent"] == Intent.REPAIR and not state["fault"]:
            filled = [k for k in ("order_no", "item_id", "device_id") if state.get(k)]
            if choose(state["message"], [slot, "fault"], filled) == "fault":
                return "ask_fault"
        return "ask_" + slot

    def after_collection(state: WorkflowState) -> str:
        decision = state["decision"].get("decision")
        if decision == "CONFIRMED":
            return "create_ticket"
        if decision == "DECLINED":
            return "decline"
        if state["intent"] == Intent.REFUND and not refunds_enabled:
            return "defer_refund"
        if state["intent"] == Intent.UNKNOWN:
            return "clarify_intent"
        return "query_order" if state["order_no"] else missing(state, "order")

    def query_order(state: WorkflowState) -> WorkflowState:
        order = tools.order(state["order_no"])
        selected = state["item_id"]
        item = next((item for item in order.items if item.order_item_id == selected), None)
        if item is None and selected is None and len(order.items) == 1:
            item = order.items[0]
        return {"order": order, **({"item": item} if item is not None else {})}

    def after_order(state: WorkflowState) -> str:
        if "item" not in state:
            return missing(state, "item")
        if state["intent"] == Intent.REFUND:
            return "collect_refund_reason"
        return "query_warranty" if state["intent"] == Intent.WARRANTY else "select_device"

    def collect_refund_reason(state: WorkflowState) -> WorkflowState:
        order_no, item_id = state["order"].order_no, state["item"].order_item_id
        supplied = state.get("refund_input")
        if supplied and supplied["orderNo"] == order_no and supplied["orderItemId"] == item_id:
            return {"refund_ready": True}
        return wait("REFUND_REASON", "请填写该订单项的退款理由", {"orderNo": order_no, "orderItemId": item_id})

    def query_warranty(state: WorkflowState) -> WorkflowState:
        return {"warranty": tools.warranty(state["order"].order_no, state["item"].order_item_id)}

    def cite_policy(state: WorkflowState) -> WorkflowState:
        result = state["warranty"]
        order_no = state["order"].order_no
        refs = {
            "orderNo": order_no, "orderItemId": result.order_item_id, "warrantyStatus": result.status,
            "evaluatedOn": result.evaluated_on.isoformat(), "signedOn": result.signed_on.isoformat() if result.signed_on else None,
            "expiresOn": result.expires_on.isoformat() if result.expires_on else None,
            "reasonCode": result.reason_code, "policyRefs": [],
        }
        output = {"outcome": "WARRANTY_RESULT", "message": "已查询保修状态", "flags": ["EVIDENCE_INSUFFICIENT"], "refs": refs}
        if not result.rule or not result.signed_on:
            return {"result": output}
        rule = result.rule
        filters = SearchFilters(kind="policy", model=state["item"].model, source_ref=rule.source_ref,
                                version=rule.version, signed_on=result.signed_on)
        hits, _ = lookup("订单项签收后保修期限为几个月", filters)
        terms = {int(match[1]) for hit in hits for match in POLICY_TERM.finditer(hit.chunk.text)}
        conflicts = terms - {rule.term_months}
        if conflicts:
            output["flags"] = ["POLICY_CONFLICT", "REVIEW_REQUIRED"]
            return {"result": output, "bad_case": {
                "caseId": str(uuid5(NAMESPACE_URL, f"servicepilot:{tools.command_id}:conflict")),
                "category": "POLICY_CONFLICT", "reviewRequired": True,
                "inputSummary": {"orderNo": order_no, "orderItemId": result.order_item_id,
                                 "evaluatedOn": refs["evaluatedOn"], "sourceRef": rule.source_ref, "version": rule.version},
                "expectedSummary": {"termMonths": rule.term_months}, "actualSummary": {"termMonths": min(conflicts)},
            }}
        if rule.term_months in terms:
            output["flags"] = []
            refs["policyRefs"] = [{"sourceRef": rule.source_ref, "version": rule.version}]
        return {"result": output}

    def select_device(state: WorkflowState) -> WorkflowState:
        devices = state["item"].devices
        selected = state["device_id"]
        if selected is None and len(devices) == 1:
            selected = devices[0].device_instance_id
        return {"device_id": selected if any(device.device_instance_id == selected for device in devices) else None}

    def after_device(state: WorkflowState) -> str:
        if not state["item"].devices:
            return "missing_device"
        if not state["device_id"]:
            return missing(state, "device")
        return "analyze_fault" if state["fault"] else "ask_fault"

    def analyze_fault(state: WorkflowState) -> WorkflowState:
        filters = SearchFilters(kind="case", model=state["item"].model)
        fault = redact_dependency_text(state["fault"])
        hits, index = lookup(fault, filters)
        findings = summarize(fault, hits, index.chunks.values()) if hits else []
        return {"recommendation": render(findings)}

    def prepare_draft(state: WorkflowState) -> WorkflowState:
        draft = tools.draft(state["order"].order_no, state["item"].order_item_id, state["device_id"],
                            state["fault"], state["recommendation"])
        return wait("REPAIR_CONFIRMATION", "请确认维修草稿", {}, str(draft.confirmation_id))

    def create_ticket(state: WorkflowState) -> WorkflowState:
        decision = state["decision"]
        return {"ticket": tools.create_ticket(UUID(str(decision["confirmationId"])), int(decision["draftVersion"]))}

    def verify_ticket(state: WorkflowState) -> WorkflowState:
        ticket = tools.verify_ticket(state["ticket"])
        return {"result": {"outcome": "TICKET_CREATED", "message": "维修工单已创建", "flags": [],
                           "refs": {"ticketNo": ticket.ticket_no}}}

    graph = StateGraph(WorkflowState)
    nodes = {
        "identify_intent": identify, "collect_inputs": collect_inputs, "query_order": query_order,
        "ask_order": lambda _: wait("ORDER_INFO", "请提供一个明确的订单号", {"requiredFields": ["orderNo"]}),
        "ask_item": lambda state: wait("ORDER_INFO", "请选择具体订单项", {
            "requiredFields": ["orderItemId"], "orderNo": state["order"].order_no,
        }),
        "query_warranty": query_warranty, "cite_policy": cite_policy, "select_device": select_device,
        "collect_refund_reason": collect_refund_reason,
        "ask_device": lambda state: wait("REPAIR_DEVICE", "请选择本次维修的设备", {
            "orderNo": state["order"].order_no, "orderItemId": state["item"].order_item_id,
        }),
        "ask_fault": lambda _: wait("FAULT_DETAILS", "请描述故障现象", {}),
        "analyze_fault": analyze_fault, "prepare_draft": prepare_draft, "create_ticket": create_ticket,
        "verify_ticket": verify_ticket,
        "decline": lambda _: no_action("REPAIR_DECLINED", "客户已拒绝维修草稿"),
        "missing_device": lambda _: no_action("NO_REGISTERED_DEVICE", "当前订单项没有可验证的设备，请联系售后"),
        "defer_refund": lambda _: no_action("REFUND_DEFERRED", "退款申请流程尚未开放"),
        "clarify_intent": lambda _: no_action("INTENT_UNCLEAR", "请说明要查询保修还是申请维修"),
    }
    for name, node in nodes.items():
        graph.add_node(name, observe_node(name, node))
    graph.add_edge(START, "identify_intent")
    graph.add_edge("identify_intent", "collect_inputs")
    graph.add_conditional_edges("collect_inputs", after_collection, [
        "query_order", "ask_order", "ask_fault", "create_ticket", "decline", "defer_refund", "clarify_intent",
    ])
    graph.add_conditional_edges("query_order", after_order, ["ask_item", "ask_fault", "query_warranty", "select_device", "collect_refund_reason"])
    graph.add_conditional_edges("select_device", after_device, ["missing_device", "ask_device", "ask_fault", "analyze_fault"])
    graph.add_edge("query_warranty", "cite_policy")
    graph.add_edge("analyze_fault", "prepare_draft")
    graph.add_edge("create_ticket", "verify_ticket")
    for node in ("ask_order", "ask_item", "cite_policy", "missing_device", "ask_device", "ask_fault", "prepare_draft", "collect_refund_reason",
                 "verify_ticket", "decline", "defer_refund", "clarify_intent"):
        graph.add_edge(node, END)
    return graph.compile()


def initial_state(context: TaskContext, history: list[InputRecord]) -> WorkflowState:
    state: WorkflowState = {"message": context.request_text, "history": history}
    if context.intent is not None:
        state["intent"] = Intent(context.intent)
    return state
