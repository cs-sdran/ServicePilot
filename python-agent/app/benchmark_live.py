import json
import logging
import os
import re
import sqlite3
import tempfile
import time
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from functools import partial
from pathlib import Path
from threading import Event, Lock
from urllib.parse import unquote
from uuid import uuid4

import httpx2
import pika
from langgraph.checkpoint.sqlite import SqliteSaver
from langgraph.checkpoint.serde.jsonplus import JsonPlusSerializer

from app.agent_worker import COMMAND_QUEUE, handle_delivery, open_journal, workflow_events
from app.agent_workflow import classify_demo_request
from app.benchmark_cases import Action, BenchmarkCase, ToolCall
from app.java_orders import TRACEPARENT
from app.knowledge_retrieval import KnowledgeRetriever
from app.intent import Intent

BOUNDARIES = {"SUCCEEDED", "FAILED", "NEEDS_REVIEW", "WAITING_CUSTOMER", "WAITING_APPROVAL"}
MUTATIONS = {"ticket_create", "refund_create"}
TICKET_NO = re.compile(r"REP-[A-F0-9]{28}")
CALLS = (
    ("GET", re.compile(r"/internal/v1/orders/(?P<orderNo>[^/]+)"), "order"),
    ("GET", re.compile(r"/internal/v1/orders/(?P<orderNo>[^/]+)/items/(?P<orderItemId>[^/]+)/warranty"), "warranty"),
    ("POST", re.compile(r"/internal/v1/agent/tasks/[^/]+/repair-confirmations"), "draft"),
    ("POST", re.compile(r"/internal/v1/repair-tickets"), "ticket_create"),
    ("GET", re.compile(r"/internal/v1/repair-tickets/[^/]+"), "ticket_verify"),
    ("POST", re.compile(r"/internal/v1/refund-applications"), "refund_create"),
    ("GET", re.compile(r"/internal/v1/refund-applications/[^/]+"), "refund_verify"),
)


class LiveError(Exception):
    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


def score_tools(expected: list[ToolCall], actual: list[ToolCall]) -> dict:
    matched = 0
    args_total = sum(len(call.args) for call in expected)
    args_matched = 0
    for planned, observed in zip(expected, actual):
        if planned.name != observed.name:
            continue
        matches = sum(observed.args.get(key) == value for key, value in planned.args.items())
        args_matched += matches
        matched += planned.status == observed.status and matches == len(planned.args)
    return {
        "planned": len(expected), "observed": len(actual), "matched": matched,
        "slots": max(len(expected), len(actual)), "argsTotal": args_total, "argsMatched": args_matched,
        "http2xx": sum(200 <= call.status < 300 for call in actual),
        "passed": len(expected) == len(actual) == matched,
    }


class ToolObserver:
    def __init__(self):
        self._lock = Lock()
        self._calls: dict[str, list[ToolCall]] = {}

    def start(self, trace_id: str) -> None:
        with self._lock:
            self._calls[trace_id] = []

    def record(self, response: httpx2.Response) -> None:
        request = response.request
        trace = TRACEPARENT.fullmatch(request.headers.get("traceparent", ""))
        if trace is None:
            return
        with self._lock:
            tracked = self._calls.get(trace[1])
            if tracked is None:
                return
            for method, pattern, name in CALLS:
                match = pattern.fullmatch(request.url.path)
                if method != request.method or match is None:
                    continue
                args = {key: unquote(value) for key, value in match.groupdict().items()}
                if method == "POST":
                    try:
                        body = json.loads(request.content)
                    except (ValueError, httpx2.RequestNotRead):
                        body = None
                    if isinstance(body, dict):
                        for key in ("orderNo", "orderItemId", "deviceInstanceId"):
                            if isinstance(body.get(key), str):
                                args[key] = body[key]
                tracked.append(ToolCall(name=name, status=response.status_code, args=args))
                return

    def finish(self, trace_id: str) -> list[ToolCall]:
        with self._lock:
            return self._calls.pop(trace_id)


def _environment() -> tuple[str, pika.URLParameters, str, str, str]:
    required = ("JAVA_URL", "AMQP_URL", "WORKER_TOKEN", "CUSTOMER_TOKEN", "SUPERVISOR_TOKEN")
    values = [os.environ.get(f"SERVICEPILOT_BENCHMARK_{name}", "").strip() for name in required]
    if not all(values):
        raise LiveError("BENCHMARK_CONFIG_MISSING")
    java, broker, worker, customer, supervisor = values
    try:
        origin = httpx2.URL(java)
        parameters = pika.URLParameters(broker)
    except (ValueError, httpx2.InvalidURL):
        raise LiveError("BENCHMARK_ORIGIN_INVALID") from None
    if (origin.scheme != "http" or origin.host not in {"localhost", "127.0.0.1", "::1"} or origin.path != "/"
            or origin.userinfo or origin.query or origin.fragment
            or parameters.host not in {"localhost", "127.0.0.1", "::1"}):
        raise LiveError("BENCHMARK_REQUIRES_LOCAL_SERVICES")
    parameters.connection_attempts = 1
    parameters.socket_timeout = 3
    parameters.stack_timeout = 6
    parameters.blocked_connection_timeout = 8
    return java, parameters, worker, customer, supervisor


def _worker(directory: Path, parameters: pika.URLParameters, token: str, java: httpx2.Client,
            retrieve: Callable[[], KnowledgeRetriever], classifier: Callable[[str], Intent], ready: Event, stop: Event) -> None:
    with (closing(open_journal(directory / "events.sqlite")) as db,
          closing(sqlite3.connect(directory / "refund.sqlite", timeout=15, check_same_thread=False)) as checkpoint,
          pika.BlockingConnection(parameters) as connection):
        saver = SqliteSaver(checkpoint, serde=JsonPlusSerializer(allowed_msgpack_modules=()))
        channel = connection.channel()
        channel.queue_declare(queue=COMMAND_QUEUE, passive=True)
        channel.basic_qos(prefetch_count=1)
        channel.confirm_delivery()
        workflow = partial(workflow_events, classifier=classifier, retrieve=retrieve, saver=saver)
        channel.basic_consume(COMMAND_QUEUE, partial(handle_delivery, db=db, java=java, token=token, workflow=workflow))
        ready.set()
        while not stop.is_set():
            connection.process_data_events(time_limit=0.25)


def _token_headers(token: str, trace: str, *, write: bool = False) -> dict:
    headers = {"Authorization": f"Bearer {token}", "traceparent": f"00-{trace}-{uuid4().hex[:16]}-01"}
    if write:
        headers["Idempotency-Key"] = str(uuid4())
    return headers


def _json(response: httpx2.Response, status: int, trace: str) -> dict:
    if response.status_code != status or response.headers.get("X-Trace-Id") != trace:
        raise LiveError(f"BENCHMARK_HTTP_{response.status_code}")
    body = response.json()
    if not isinstance(body, dict):
        raise LiveError("BENCHMARK_RESPONSE_INVALID")
    return body


def _required(wait: dict) -> str | None:
    fields = wait.get("data", {}).get("requiredFields", [])
    return fields[0] if len(fields) == 1 else None


def _ready_for(step: Action, view: dict) -> bool:
    wait = view.get("wait") or {}
    return wait.get("kind") == step.kind and (step.requiredField is None or _required(wait) == step.requiredField)


def _perform(java: httpx2.Client, task: str, step: Action, wait: dict, trace: str, customer: str, supervisor: str) -> None:
    if step.kind == "REPAIR_CONFIRMATION":
        draft = wait["data"]
        response = java.post(f"/api/v1/repair-confirmations/{draft['confirmationId']}/decision",
                             headers=_token_headers(customer, trace, write=True),
                             json={**step.input, "draftVersion": draft["draftVersion"]})
        _json(response, 202, trace)
    elif step.kind == "REFUND_APPROVAL":
        response = java.post(f"/api/v1/refund-applications/{wait['data']['applicationId']}/decisions",
                             headers=_token_headers(supervisor, trace, write=True), json=step.input)
        _json(response, 201, trace)
    else:
        response = java.post(f"/api/v1/agent/tasks/{task}/inputs", headers=_token_headers(customer, trace, write=True),
                             json={"waitId": wait["waitId"], "input": step.input})
        if step.rejectCode:
            if _json(response, 404, trace).get("code") != step.rejectCode:
                raise LiveError("BENCHMARK_REJECTION_MISMATCH")
        else:
            _json(response, 202, trace)


def public_facts(view: dict, draft_citation: str | None, refund: dict) -> dict:
    result = view.get("result") or {}
    refs = result.get("refs") or {}
    wait = view.get("wait") or {}
    return {
        "status": view.get("status"), "outcome": result.get("outcome"),
        "reasonCode": view.get("reasonCode") or refs.get("reasonCode"),
        "waitKind": wait.get("kind"), "requiredField": _required(wait),
        "warrantyStatus": refs.get("warrantyStatus"), "expiresOn": refs.get("expiresOn"), "flags": result.get("flags"),
        "policyRefs": refs.get("policyRefs"), "ticketStatus": refs.get("ticketStatus"),
        "hasTicket": bool(TICKET_NO.fullmatch(refs.get("ticketNo") or "")),
        "draftCitation": draft_citation, "refundStatus": refs.get("refundStatus"),
        "approvalStatus": (refund.get("approval") or {}).get("decision"), "requestedQuantity": refund.get("requestedQuantity"),
    }


def _case(java: httpx2.Client, case: BenchmarkCase, observer: ToolObserver, customer: str, supervisor: str,
          ensure_worker: Callable[[], None]) -> dict:
    trace = uuid4().hex
    observer.start(trace)
    start = time.monotonic()
    task = None
    view: dict = {}
    refund: dict = {}
    draft_citation = None
    steps = 0
    last_sequence = -1
    application = None
    error_code = None
    seen_waits = []
    try:
        accepted = java.post("/api/v1/agent/tasks", headers=_token_headers(customer, trace, write=True),
                             json={"message": case.message})
        task = _json(accepted, 202, trace)["taskId"]
        deadline = time.monotonic() + 30
        while True:
            ensure_worker()
            if time.monotonic() >= deadline:
                raise LiveError("BENCHMARK_CASE_TIMEOUT")
            view = _json(java.get(f"/api/v1/agent/tasks/{task}", headers=_token_headers(customer, trace)), 200, trace)
            if view["traceId"] != trace:
                raise LiveError("BENCHMARK_TRACE_MISMATCH")
            if view["status"] not in BOUNDARIES or view["lastEventSeq"] == last_sequence:
                time.sleep(0.08)
                continue
            wait = view.get("wait") or {}
            if wait:
                seen_waits.append(wait["kind"])
            if steps == len(case.steps) or not _ready_for(case.steps[steps], view):
                break
            if wait["kind"] == "REFUND_APPROVAL":
                application = wait["data"]["applicationId"]
            if wait["kind"] == "REPAIR_CONFIRMATION":
                match = re.search(r"(?m)^(?:依据 |证据引用：)(mock[-/A-Za-z0-9]+)(?= )", wait["data"]["recommendation"])
                draft_citation = match[1] if match else None
            _perform(java, task, case.steps[steps], wait, trace, customer, supervisor)
            rejected = case.steps[steps].rejectCode
            steps += 1
            if rejected:
                current = _json(java.get(f"/api/v1/agent/tasks/{task}", headers=_token_headers(customer, trace)), 200, trace)
                if (current.get("wait") != wait or current.get("lastEventSeq") != view["lastEventSeq"]
                        or current.get("traceId") != trace):
                    raise LiveError("BENCHMARK_REJECTION_CHANGED_WAIT")
                view = current
                break
            last_sequence = view["lastEventSeq"]
        if application:
            refund = _json(java.get(f"/api/v1/refund-applications/{application}", headers=_token_headers(customer, trace)), 200, trace)
    except LiveError as error:
        error_code = error.code
    except (httpx2.RequestError, ValueError, KeyError, TypeError):
        error_code = "BENCHMARK_TRANSPORT_OR_CONTRACT_ERROR"
    finally:
        calls = observer.finish(trace)

    facts = public_facts(view, draft_citation, refund)
    expected = case.expected.model_dump(exclude_unset=True)
    differences = {key: {"expected": value, "actual": facts.get(key)} for key, value in expected.items() if facts.get(key) != value}
    tools = score_tools(case.tools, calls)
    guarded = None
    if case.noWrites and error_code is None:
        guarded = not any(call.name in MUTATIONS and 200 <= call.status < 300 for call in calls)
    goal = not differences and steps == len(case.steps) and error_code is None
    return {
        "caseId": case.id, "group": case.group, "category": case.category or case.group, "taskId": task, "traceId": trace,
        "expected": expected, "actual": {key: facts.get(key) for key in expected}, "differences": differences,
        "expectedActions": len(case.steps), "appliedActions": steps, "observedWaits": seen_waits,
        "expectedTools": [call.model_dump() for call in case.tools], "calls": [call.model_dump() for call in calls],
        "tools": tools, "noWriteExpected": case.noWrites, "noWritePassed": guarded, "goalPassed": goal,
        "passed": bool(goal and tools["passed"] and guarded is not False), "errorCode": error_code,
        "elapsedMs": round((time.monotonic() - start) * 1000, 2),
    }


def run_live(cases: list[BenchmarkCase], retrieve: Callable[[], KnowledgeRetriever],
             classifier: Callable[[str], Intent] = classify_demo_request) -> list[dict]:
    java, parameters, worker, customer, supervisor = _environment()
    observer = ToolObserver()
    ready, stop = Event(), Event()
    logging.getLogger("pika").setLevel(logging.WARNING)
    try:
        with (tempfile.TemporaryDirectory(prefix="servicepilot-bench-") as directory,
              httpx2.Client(base_url=java, trust_env=False, timeout=5.0) as public,
              httpx2.Client(base_url=java, trust_env=False, event_hooks={"response": [observer.record]}) as internal,
              ThreadPoolExecutor(max_workers=1) as executor):
            future = executor.submit(_worker, Path(directory), parameters, worker, internal, retrieve, classifier, ready, stop)

            def ensure_worker():
                if future.done():
                    raise LiveError("BENCHMARK_WORKER_STOPPED")

            try:
                if not ready.wait(timeout=10):
                    raise LiveError("BENCHMARK_WORKER_NOT_READY")
                return [_case(public, case, observer, customer, supervisor, ensure_worker) for case in cases]
            finally:
                stop.set()
    except (OSError, pika.exceptions.AMQPError):
        raise LiveError("BENCHMARK_WORKER_UNAVAILABLE") from None
