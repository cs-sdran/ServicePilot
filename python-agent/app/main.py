from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from functools import partial

from fastapi import FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import Field

from app.dialogue import Assistant, Conversation
from app.intent import IntentRequest, IntentResult
from app.intent_graph import NextStep, build_intent_graph
from app.intent_llm import IntentLlmError, classify_intent, open_configured_model


class IntentRouteResponse(IntentResult):
    next_step: NextStep = Field(serialization_alias="nextStep")


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncIterator[None]:
    app.state.assistant = Assistant()
    app.state.intent_graph = None
    try:
        client, model = open_configured_model()
    except IntentLlmError:
        yield
        return

    with client:
        app.state.assistant = Assistant(client, model)
        app.state.intent_graph = build_intent_graph(partial(classify_intent, client, model))
        try:
            yield
        finally:
            app.state.intent_graph = None
            app.state.assistant = Assistant()


app = FastAPI(title="ServicePilot Python Agent", version="1.0.0", lifespan=lifespan)


@app.exception_handler(RequestValidationError)
async def invalid_request(_request: Request, _error: RequestValidationError) -> JSONResponse:
    return JSONResponse(status_code=422, content={
        "detail": {"code": "VALIDATION_FAILED", "message": "The request does not match the expected fields."},
    })


@app.post("/dev/v1/intent/clarify")
def clarify(body: Conversation, request: Request):
    if sum(len(t.message) + 1 for t in body.turns) > 2001:
        raise HTTPException(422, "Conversation too long")
    return request.app.state.assistant.clarify(body)


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "UP"}


@app.post(
    "/dev/v1/intent/route",
    responses={
        502: {"description": "Model request failed or returned no usable result"},
        503: {"description": "Model configuration unavailable"},
        504: {"description": "Model request timed out"},
    },
)
def route_message(body: IntentRequest, request: Request) -> IntentRouteResponse:
    graph = request.app.state.intent_graph
    if graph is None:
        raise HTTPException(
            status_code=503,
            detail={"code": "LLM_CONFIG_ERROR", "message": "Model configuration is unavailable."},
        )

    try:
        result = graph.invoke({"message": body.message})
    except IntentLlmError as error:
        raise HTTPException(
            status_code=504 if error.code == "LLM_TIMEOUT" else 502,
            detail={"code": error.code, "message": str(error)},
        ) from None

    return IntentRouteResponse.model_validate(result)
