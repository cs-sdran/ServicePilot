import json
import logging
import os
import re
import time
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass
from datetime import datetime, timezone
from functools import cache, wraps
from pathlib import Path
from threading import Lock

from langgraph.errors import GraphInterrupt
from opentelemetry import trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor, SpanExporter, SpanExportResult
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator

PROPAGATOR = TraceContextTextMapPropagator()
logger = logging.getLogger(__name__)


class JsonlExporter(SpanExporter):
    def __init__(self, path: Path):
        self.path = path
        self.lock = Lock()
        self.warned = False

    def export(self, spans):
        with self.lock:
            try:
                self.path.parent.mkdir(parents=True, exist_ok=True)
                with self.path.open("a", encoding="utf-8") as file:
                    for span in spans:
                        row = {
                            "service": "python-agent", "name": span.name, "traceId": f"{span.context.trace_id:032x}",
                            "spanId": f"{span.context.span_id:016x}",
                            "parentSpanId": f"{span.parent.span_id:016x}" if span.parent and span.parent.is_valid else None,
                            "startUnixNanos": span.start_time, "durationMs": (span.end_time - span.start_time) / 1_000_000,
                            "status": span.status.status_code.name, "attributes": dict(span.attributes),
                        }
                        file.write(json.dumps(row, ensure_ascii=False) + "\n")
            except (OSError, ValueError) as unavailable:
                if not self.warned:
                    logger.warning("Trace export unavailable (%s)", type(unavailable).__name__)
                    self.warned = True
                return SpanExportResult.FAILURE
        return SpanExportResult.SUCCESS


@cache
def _tracer():
    provider = TracerProvider()
    if file := os.environ.get("SERVICEPILOT_PYTHON_TRACE_FILE"):
        provider.add_span_processor(SimpleSpanProcessor(JsonlExporter(Path(file))))
    return provider.get_tracer("servicepilot.python")


def current_traceparent() -> str | None:
    carrier = {}
    PROPAGATOR.inject(carrier)
    return carrier.get("traceparent")


@contextmanager
def span(name: str, *, traceparent: str | None = None, kind=trace.SpanKind.INTERNAL, attributes=None):
    context = PROPAGATOR.extract({"traceparent": traceparent}) if traceparent else None
    with _tracer().start_as_current_span(name, context=context, kind=kind, attributes=attributes,
                                         record_exception=False, set_status_on_exception=False) as current:
        try:
            yield current
        except GraphInterrupt:
            current.set_attribute("servicepilot.paused", True)
            raise
        except Exception as error:
            current.set_status(trace.StatusCode.ERROR)
            current.set_attribute("error.type", type(error).__name__)
            raise


@dataclass
class NodeObservation:
    name: str
    span_id: str
    parent_id: str | None
    start: str
    duration_ms: int = 0
    failed: bool = False
    model: str | None = None
    usage: dict[str, int] | None = None


_observations: ContextVar[dict[str, NodeObservation] | None] = ContextVar("node_observations", default=None)
_node: ContextVar[NodeObservation | None] = ContextVar("current_node_observation", default=None)


@contextmanager
def observe_command(task_id: str, traceparent: str):
    observed = {}
    token = _observations.set(observed)
    try:
        with span("agent.command.consume", traceparent=traceparent, kind=trace.SpanKind.CONSUMER,
                  attributes={"servicepilot.task_id": task_id}):
            yield observed
    finally:
        _observations.reset(token)


def observe_node(name, action):
    @wraps(action)
    def execute(*args, **kwargs):
        parent = trace.get_current_span().get_span_context()
        with span(f"agent.node.{name}", attributes={"servicepilot.node": name}) as current:
            observed = NodeObservation(
                name, f"{current.get_span_context().span_id:016x}",
                f"{parent.span_id:016x}" if parent.is_valid else None,
                datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
            )
            token = _node.set(observed)
            start = time.monotonic_ns()
            try:
                return action(*args, **kwargs)
            except GraphInterrupt:
                raise
            except Exception:
                observed.failed = True
                raise
            finally:
                observed.duration_ms = (time.monotonic_ns() - start) // 1_000_000
                if (captured := _observations.get()) is not None:
                    captured[name] = observed
                _node.reset(token)
    return execute


def record_model_usage(model: str, usage: dict[str, int] | None = None) -> None:
    name = model if re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:/-]{0,63}", model) else "configured-model"
    active = trace.get_current_span()
    active.set_attribute("gen_ai.request.model", name)
    if usage is not None:
        active.set_attribute("gen_ai.usage.input_tokens", usage["inputTokens"])
        active.set_attribute("gen_ai.usage.output_tokens", usage["outputTokens"])
    if (node := _node.get()) is not None:
        node.model = name
        if usage is not None:
            node.usage = usage
