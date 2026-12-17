import hashlib
import json
import logging
import os
import sqlite3
import time
from contextlib import ExitStack, closing
from datetime import datetime, timedelta, timezone
from functools import cache, partial
from pathlib import Path
from typing import Annotated, Literal, TypeAlias
from uuid import UUID, uuid4

import httpx2
import pika
from langgraph.checkpoint.serde.jsonplus import JsonPlusSerializer
from langgraph.checkpoint.sqlite import SqliteSaver
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, ValidationError

from app.agent_workflow import ORDER_REFERENCE, build_workflow, classify_demo_request, initial_state, no_action
from app.dialogue import Assistant
from app.intent_llm import IntentLlmError, open_configured_model
from app.java_orders import TRACEPARENT, JavaOrderError, fetch_task_context, query_order
from app.knowledge_retrieval import open_retriever
from app.refund_workflow import RefundWorkflow
from app.telemetry import NodeObservation, current_traceparent, observe_command, observe_node
from app.workflow_tools import WorkflowTools

EXCHANGE = "servicepilot.agent.v1"
COMMAND_QUEUE = "servicepilot.agent.commands.v1"
EVENT_KEY = "agent.task.event.v1"
WORKFLOW_REDELIVERIES = 2
logger = logging.getLogger(__name__)


class CommandEnvelope(BaseModel):
    model_config = ConfigDict(extra="forbid")

    schema_version: Literal[1] = Field(alias="schemaVersion")
    message_id: UUID = Field(alias="messageId")
    task_id: UUID = Field(alias="taskId")
    trace_id: str = Field(alias="traceId")
    traceparent: str
    occurred_at: AwareDatetime = Field(alias="occurredAt")

    def parent_span(self) -> str:
        trace = TRACEPARENT.fullmatch(self.traceparent)
        if (not trace or self.trace_id != trace[1] or int(trace[1], 16) == 0 or int(trace[2], 16) == 0
                or self.occurred_at.utcoffset() != timedelta(0)):
            raise ValueError("Invalid command trace or time")
        return trace[2]


class StartCommand(CommandEnvelope):
    type: Literal["agent.task.start.v1"]
    payload: dict = Field(max_length=0)


class CustomerResumePayload(BaseModel):
    model_config = ConfigDict(extra="forbid")

    wait_id: UUID = Field(alias="waitId")
    reason: Literal["CUSTOMER_INPUT"]
    ref_id: UUID = Field(alias="refId")


class ApprovalResumePayload(BaseModel):
    model_config = ConfigDict(extra="forbid")

    wait_id: UUID = Field(alias="waitId")
    reason: Literal["REFUND_DECISION"]
    ref_id: str = Field(alias="refId", pattern=r"^[1-9][0-9]{0,19}$")


class ResumeCommand(CommandEnvelope):
    type: Literal["agent.task.resume.v1"]
    payload: Annotated[CustomerResumePayload | ApprovalResumePayload, Field(discriminator="reason")]


TaskCommand: TypeAlias = StartCommand | ResumeCommand


def open_journal(path: Path) -> sqlite3.Connection:
    path.parent.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(path, timeout=15)
    db.execute("""
        CREATE TABLE IF NOT EXISTS processed_command (
            task_id TEXT PRIMARY KEY, message_id TEXT NOT NULL UNIQUE,
            command_digest BLOB NOT NULL, events TEXT NOT NULL
        )
        """)
    db.execute("""
        CREATE TABLE IF NOT EXISTS processed_resume (
            task_id TEXT NOT NULL, wait_id TEXT NOT NULL, message_id TEXT NOT NULL UNIQUE,
            command_digest BLOB NOT NULL, events TEXT NOT NULL,
            PRIMARY KEY (task_id, wait_id)
        )
    """)
    return db


def event_envelope(command: TaskCommand, sequence: int, kind: str, node: str, duration: int,
                   span_id: str, data: dict, error: str | None = None, observation: NodeObservation | None = None) -> dict:
    if observation is not None:
        span_id, duration = observation.span_id, observation.duration_ms
    active = current_traceparent()
    parent = observation.parent_id if observation else (active[36:52] if active and active[36:52] != span_id
                                                         else command.parent_span())
    return {
        "schemaVersion": 1, "messageId": str(uuid4()), "type": EVENT_KEY, "taskId": str(command.task_id),
        "traceId": command.trace_id, "traceparent": f"00-{command.trace_id}-{span_id}-{command.traceparent[-2:]}",
        "occurredAt": observation.start if observation else datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        "payload": {
            "eventSeq": sequence, "eventType": kind, "nodeName": node, "durationMs": duration,
            "status": "ERROR" if error else "OK", "parentSpanId": parent,
            "modelName": observation.model if observation and node == "identify_intent" else None,
            "tokenUsage": observation.usage if observation and node == "identify_intent" else None,
            "errorCode": error, "data": data,
        },
    }


def order_outcome(command: StartCommand, java: httpx2.Client, token: str, traceparent: str) -> dict:
    context = fetch_task_context(java, task_id=command.task_id, service_token=token, traceparent=traceparent)
    references = {reference.upper() for reference in ORDER_REFERENCE.findall(context.request_text)}
    if len(references) != 1:
        message, refs = "请提供一个明确的订单号", {"reasonCode": "ORDER_NUMBER_REQUIRED"}
    else:
        try:
            order = query_order(java, order_no=references.pop(), task_id=command.task_id,
                                service_token=token, traceparent=traceparent)
        except JavaOrderError as failure:
            if failure.code != "RESOURCE_NOT_FOUND":
                raise
            message, refs = "订单不可访问", {"reasonCode": "RESOURCE_NOT_FOUND"}
        else:
            message = "已查询订单"
            refs = {"reasonCode": "ORDER_LOOKUP_COMPLETED", "orderNo": order.order_no}
    return {"outcome": "NO_ACTION", "message": message, "flags": [], "refs": refs}


def lookup_events(command: StartCommand, java: httpx2.Client, service_token: str, delivery_count: int) -> list[dict]:
    with observe_command(str(command.task_id), command.traceparent) as observed:
        call_traceparent = current_traceparent()
        call_span = call_traceparent[36:52]
        started = event_envelope(command, 1, "STARTED", "order_task_start", 0, call_span, {})
        try:
            data = observe_node("query_order", order_outcome)(command, java, service_token, call_traceparent)
        except JavaOrderError as failure:
            if retryable_java(failure) and delivery_count < WORKFLOW_REDELIVERIES:
                raise
            kind, error = "FAILED", failure.code
            data = {"reasonCode": error, "message": "订单查询未完成"}
        else:
            kind, error = "COMPLETED", None
        finished = event_envelope(command, 2, kind, "query_order", 0, call_span, data, error, observed.get("query_order"))
        return [started, finished]


def retryable_java(error: JavaOrderError) -> bool:
    return error.retryable or error.code in {"JAVA_CONNECTION_FAILED", "JAVA_INVALID_RESPONSE"}


def workflow_events(command: TaskCommand, java: httpx2.Client, token: str, delivery_count: int, *, retrieve,
                    classifier, saver: SqliteSaver | None = None) -> list[dict]:
    with observe_command(str(command.task_id), command.traceparent) as observed:
        return _workflow_events(command, java, token, delivery_count, retrieve, classifier, saver, observed)


def _workflow_events(command, java, token, delivery_count, retrieve, classifier, saver, observed):
    traceparent = current_traceparent()
    call_span = traceparent[36:52]
    tools = WorkflowTools(java, command.task_id, token, traceparent, command.message_id)
    clock = time.monotonic()
    events = []
    sequence = 0

    def emit(kind, node, data, error=None):
        events.append(event_envelope(command, sequence + len(events) + 1, kind, node,
                                     int((time.monotonic() - clock) * 1000), call_span, data, error, observed.get(node)))

    def last_failed_node():
        return next((name for name, timing in reversed(observed.items()) if timing.failed), "workflow_failure")

    def review(code, wait_id=None):
        emit("REVIEW_REQUIRED", last_failed_node(), {"reasonCode": code, "waitId": wait_id}, code)
        return events

    submitted = None
    if isinstance(command, ResumeCommand):
        context = observe_node("fetch_context", tools.context)()
        approval = isinstance(command.payload, ApprovalResumePayload)
        expected = "WAITING_APPROVAL" if approval else "WAITING_CUSTOMER"
        if context.status != expected or context.intent is None or context.last_event_seq < 1:
            raise ValueError("The resume command has no active waiting state")
        sequence = context.last_event_seq
        wait_id = str(command.payload.wait_id)
        try:
            if approval:
                if saver is None or context.intent != "REFUND":
                    raise ValueError("The approval command has no active refund checkpoint")
                result = RefundWorkflow(tools, saver).resume(command.payload.wait_id, command.payload.ref_id)
                emit("RESUMED", "wait_for_approval", {"waitId": wait_id})
                emit("COMPLETED", "verify_refund_decision", result)
                return events
            submitted = observe_node("resume_input", tools.resume_input)(command.payload.ref_id, command.payload.wait_id)
        except JavaOrderError as error:
            if retryable_java(error) and delivery_count >= WORKFLOW_REDELIVERIES:
                return review("RESUME_UNCONFIRMED", wait_id)
            raise
        emit("RESUMED", "resume_input", {"waitId": wait_id})
        state = initial_state(context, submitted.history)
    else:
        emit("STARTED", "workflow_start", {})
        state = None

    try:
        if state is None:
            state = initial_state(observe_node("fetch_context", tools.context)(), [])
        graph = build_workflow(tools, retrieve, classifier, refunds_enabled=saver is not None)
        final_node = "identify_intent"
        for updates in graph.stream(state, stream_mode="updates"):
            for node, changes in updates.items():
                final_node = node
                state.update(changes)
                if node == "identify_intent" and isinstance(command, StartCommand):
                    emit("INTENT_IDENTIFIED", node, {"intent": state["intent"].value})
        if state.get("refund_ready"):
            if submitted is None or saver is None:
                raise ValueError("Refund submission requires authenticated input and checkpoint storage")
            waiting = RefundWorkflow(tools, saver).begin(submitted.input_id, submitted.wait_id)
            emit("WAITING_APPROVAL", "wait_for_approval", waiting)
            return events
    except JavaOrderError as error:
        uncertain = bool(state and (state.get("decision", {}).get("decision") == "CONFIRMED" or state.get("refund_ready")))
        if retryable_java(error):
            if delivery_count < WORKFLOW_REDELIVERIES:
                raise
            if uncertain:
                return review("WRITE_OUTCOME_UNCONFIRMED")
        if error.code == "RESOURCE_NOT_FOUND" and state is not None and "ticket" not in state and not uncertain:
            state.update(no_action("RESOURCE_NOT_FOUND", "订单不可访问"))
            final_node = "query_order"
        else:
            emit("FAILED", last_failed_node(), {"reasonCode": error.code, "message": "售后任务未完成"}, error.code)
            return events
    except IntentLlmError as error:
        if error.retryable and delivery_count < WORKFLOW_REDELIVERIES:
            raise JavaOrderError(error.code, "The model dependency is temporarily unavailable.", retryable=True) from None
        emit("FAILED", "identify_intent", {"reasonCode": error.code, "message": "售后任务未完成"}, error.code)
        return events
    except (OSError, RuntimeError) as error:
        logger.warning("Workflow dependency failed (%s) taskId=%s", type(error).__name__, command.task_id)
        code = "WORKFLOW_DEPENDENCY_UNAVAILABLE"
        if state and state.get("refund_ready"):
            if delivery_count < WORKFLOW_REDELIVERIES:
                raise JavaOrderError(code, "The refund workflow could not be confirmed.", retryable=True) from None
            return review("WRITE_OUTCOME_UNCONFIRMED")
        emit("FAILED", last_failed_node(), {"reasonCode": code, "message": "售后任务未完成"}, code)
        return events

    if "bad_case" in state:
        emit("BAD_CASE_RECORDED", "cite_policy", state["bad_case"])
    if "wait" in state:
        emit("WAITING_CUSTOMER", final_node, state["wait"])
    else:
        emit("COMPLETED", final_node, state["result"])
    return events


def events_for_delivery(db: sqlite3.Connection, command: TaskCommand, java: httpx2.Client,
                        token: str, delivery_count: int, workflow=None) -> list[dict]:
    stable_body = json.dumps(command.model_dump(mode="json", by_alias=True), sort_keys=True, separators=(",", ":"))
    digest = hashlib.sha256(stable_body.encode()).digest()
    task_id, message_id = str(command.task_id), str(command.message_id)
    with db:
        db.execute("BEGIN IMMEDIATE")
        if isinstance(command, ResumeCommand):
            wait_id = str(command.payload.wait_id)
            recorded = db.execute(
                "SELECT message_id, command_digest, events FROM processed_resume WHERE task_id = ? AND wait_id = ?",
                (task_id, wait_id),
            ).fetchone()
        else:
            recorded = db.execute(
                "SELECT message_id, command_digest, events FROM processed_command WHERE task_id = ?", (task_id,)
            ).fetchone()
        if recorded:
            if recorded[0] != message_id or recorded[1] != digest:
                raise ValueError("Conflicting task command")
            return json.loads(recorded[2])
        if workflow is None:
            if isinstance(command, ResumeCommand):
                raise ValueError("M6 workflow is required for resume commands")
            events = lookup_events(command, java, token, delivery_count)
        else:
            events = workflow(command, java, token, delivery_count)
        if isinstance(command, ResumeCommand):
            db.execute("INSERT INTO processed_resume VALUES (?, ?, ?, ?, ?)", (task_id, wait_id, message_id, digest, json.dumps(events)))
        else:
            db.execute("INSERT INTO processed_command VALUES (?, ?, ?, ?)", (task_id, message_id, digest, json.dumps(events)))
        return events


def handle_delivery(channel, method, properties, body, *, db: sqlite3.Connection, java: httpx2.Client, token: str,
                    workflow=None) -> None:
    tag = method.delivery_tag
    try:
        if len(body) > 4096:
            raise ValueError("Oversized start command")
        schema = ResumeCommand if properties.type == "agent.task.resume.v1" else StartCommand
        command = schema.model_validate_json(body, strict=True)
        command.parent_span()
        if (properties.message_id != str(command.message_id) or properties.type != command.type
                or properties.correlation_id != str(command.task_id)):
            raise ValueError("Mismatched AMQP metadata")
        deliveries = (properties.headers or {}).get("x-delivery-count", 0)
        if not isinstance(deliveries, int) or isinstance(deliveries, bool) or deliveries < 0:
            raise ValueError("Invalid AMQP delivery count")
        events = events_for_delivery(db, command, java, token, deliveries, workflow)
    except (ValidationError, ValueError, sqlite3.IntegrityError) as invalid:
        logger.warning("Command rejected (%s)", type(invalid).__name__)
        channel.basic_reject(tag, requeue=False)
        return
    except JavaOrderError as error:
        requeue = retryable_java(error)
        logger.warning("Command dependency error taskId=%s traceId=%s reason=%s retry=%s delivery=%s",
                       command.task_id, command.trace_id, error.code, requeue, deliveries)
        channel.basic_reject(tag, requeue=requeue)
        return
    except sqlite3.OperationalError as error:
        logger.warning("Command journal unavailable (%s) taskId=%s traceId=%s",
                       type(error).__name__, command.task_id, command.trace_id)
        channel.basic_reject(tag, requeue=True)
        return

    try:
        for event in events:
            properties = pika.BasicProperties(
                content_type="application/json", delivery_mode=2, message_id=event["messageId"],
                type=EVENT_KEY, correlation_id=event["taskId"],
            )
            channel.basic_publish(EXCHANGE, EVENT_KEY, json.dumps(event, separators=(",", ":")).encode(),
                                  properties=properties, mandatory=True)
    except (pika.exceptions.UnroutableError, pika.exceptions.NackError):
        channel.basic_reject(tag, requeue=True)
        return
    channel.basic_ack(tag)
    logger.info("Command acknowledged taskId=%s traceId=%s", command.task_id, command.trace_id)


def main() -> int:
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    logging.getLogger("pika").setLevel(logging.WARNING)
    logging.getLogger("httpx2").setLevel(logging.WARNING)
    broker = os.environ.get("SERVICEPILOT_AMQP_URL", "").strip()
    java_url = os.environ.get("SERVICEPILOT_JAVA_BASE_URL", "").strip()
    token = os.environ.get("SERVICEPILOT_AGENT_SERVICE_TOKEN", "").strip()
    if not (broker and java_url and token):
        logger.error("Set SERVICEPILOT_AMQP_URL, SERVICEPILOT_JAVA_BASE_URL and SERVICEPILOT_AGENT_SERVICE_TOKEN.")
        return 2
    try:
        java_origin = httpx2.URL(java_url)
        parameters = pika.URLParameters(broker)
        if not java_origin.host or java_origin.scheme not in {"http", "https"}:
            raise ValueError("Invalid Java URL")
    except (ValueError, httpx2.InvalidURL):
        logger.error("Invalid broker or Java URL configuration.")
        return 2
    parameters.connection_attempts = 1
    parameters.heartbeat = 60
    parameters.blocked_connection_timeout = 10

    journal = Path(os.environ.get("SERVICEPILOT_WORKER_JOURNAL", ".agent-worker/m4.sqlite"))
    mode = os.environ.get("SERVICEPILOT_AGENT_WORKFLOW", "m4").strip().lower()
    if mode not in {"m4", "m6", "m7"}:
        logger.error("SERVICEPILOT_AGENT_WORKFLOW must be m4, m6 or m7.")
        return 2
    try:
        with ExitStack() as resources:
            db = resources.enter_context(closing(open_journal(journal)))
            java = resources.enter_context(httpx2.Client(base_url=java_origin, trust_env=False))
            workflow = None
            if mode in {"m6", "m7"}:
                classifier = classify_demo_request
                if any(os.environ.get(f"SERVICEPILOT_LLM_{part}", "").strip() for part in ("BASE_URL", "MODEL", "API_KEY")):
                    try:
                        model_client, model = open_configured_model()
                    except IntentLlmError:
                        logger.warning("Intent model configuration unavailable (LLM_CONFIG_ERROR)")
                    else:
                        resources.enter_context(model_client)
                        classifier = Assistant(model_client, model)

                @cache
                def retrieve():
                    return resources.enter_context(closing(open_retriever()))

                saver = None
                if mode == "m7":
                    checkpoint_path = Path(os.environ.get(
                        "SERVICEPILOT_REFUND_CHECKPOINT", str(journal.with_suffix(".refund.sqlite"))
                    ))
                    if checkpoint_path.resolve() == journal.resolve():
                        logger.error("Use separate files for the event journal and refund checkpoint.")
                        return 2
                    checkpoint_path.parent.mkdir(parents=True, exist_ok=True)
                    checkpoint_db = resources.enter_context(closing(sqlite3.connect(checkpoint_path, timeout=15, check_same_thread=False)))
                    saver = SqliteSaver(checkpoint_db, serde=JsonPlusSerializer(allowed_msgpack_modules=()))
                workflow = partial(workflow_events, retrieve=retrieve, classifier=classifier, saver=saver)
            while True:
                try:
                    with pika.BlockingConnection(parameters) as connection:
                        channel = connection.channel()
                        channel.queue_declare(queue=COMMAND_QUEUE, passive=True)
                        channel.basic_qos(prefetch_count=1)
                        channel.confirm_delivery()
                        channel.basic_consume(COMMAND_QUEUE, partial(handle_delivery, db=db, java=java, token=token, workflow=workflow))
                        logger.info("Worker consuming task commands")
                        channel.start_consuming()
                except (pika.exceptions.AMQPError, OSError) as unavailable:
                    logger.warning("Broker unavailable (%s); reconnecting", type(unavailable).__name__)
                    time.sleep(2)
    except KeyboardInterrupt:
        return 0
    except IntentLlmError as error:
        logger.error("Model configuration failed (%s)", error.code)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
