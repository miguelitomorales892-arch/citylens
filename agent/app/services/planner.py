"""Configuration, deadlines, single-worker admission and redacted usage reporting."""
import asyncio
import json
import os
import re
import time
from contextlib import asynccontextmanager
from typing import Literal

from app.core.http import error
from app.schemas.discovery import extract
from app.schemas.protocol import CategoryRequest, DiscoveryRequest, validate_reply

Mode = Literal["fixture", "fixed", "simulation", "deepseek"]


class CallGate:
    """Single Uvicorn event loop. No awaits inside admission or release."""

    def __init__(self):
        self.active = 0
        self.probing = False
        self.failures = 0
        self.resume_at = 0.0

    def acquire(self, now):
        from app.models.deepseek import MAX_CALLS

        # Wait for older in-flight attempts to drain before a single half-open probe.
        if self.resume_at:
            if now < self.resume_at or self.active:
                return "circuit_open"
            self.probing = True
        if self.active >= MAX_CALLS:
            return "busy"
        self.active += 1
        return None

    def release(self, now, success, reason=None):
        self.active -= 1
        if reason in ("insufficient_balance", "auth"):
            # One denied call suffices. A late rejection can extend a shorter cooldown.
            self.probing = False
            self.failures = 3
            self.resume_at = now + 60
            return
        if self.resume_at and not self.probing:
            return  # Older attempt finishing after cooldown. Only a new probe can close the circuit.
        self.probing = False
        if success:
            self.failures = 0
            self.resume_at = 0.0
        else:
            self.failures += 1
            if self.failures >= 3:
                self.resume_at = now + 5


def live_key() -> str:
    path = os.getenv("LLM_API_KEY_FILE")
    if path is None:
        key = os.getenv("LLM_API_KEY", "")
    else:
        # If a secret mount was requested, never fall through to an inherited key.
        try:
            with open(path, "rb") as secret:
                key = secret.read(515).decode("ascii").removesuffix("\n").removesuffix("\r")
        except (OSError, ValueError):
            return ""
    return key if re.fullmatch(r"[!-~]{1,512}", key) else ""


@asynccontextmanager
async def lifespan(app):
    app.state.mode = os.getenv("CITYLENS_AGENT_MODE", "fixture")
    if app.state.mode == "auto":
        app.state.mode = "deepseek" if live_key() else "fixed"
    app.state.planner = None
    app.state.notes = None
    index_task = None
    mode = app.state.mode
    if mode in ("fixed", "deepseek") or (mode == "simulation" and not os.getenv("LLM_API_KEY")
                                         and not os.getenv("LLM_API_KEY_FILE")):
        from app.models.deepseek import DeepSeek

        key = live_key() if mode == "deepseek" else ""
        provider = DeepSeek(key, simulated=mode == "simulation") if key or mode == "simulation" else None
        try:
            app.state.planner = Planner(mode, provider)
            if os.getenv("CITYLENS_NOTE_DAILY") == "true" and os.getenv("CITYLENS_NOTE_DELTA") == "true":
                from app.consumers.note_index import prepare_index

                prepare_index()
            if os.getenv("CITYLENS_RAG_SNAPSHOT"):
                from app.rag.index import initialize
                from app.rag.service import Notes

                try:
                    app.state.notes = Notes.from_env()
                    if os.getenv("CITYLENS_RAG_AUTO_INIT") == "true" and app.state.notes.mode != "keyword":
                        app.state.notes.index_state = "pending"
                        index_task = asyncio.create_task(initialize(app.state.notes))
                except (OSError, ValueError, KeyError):
                    # A bad export disables retrieval, not planning or the original site.
                    print('{"event":"retrieval","reason":"not_configured"}', flush=True)
            yield
        finally:
            if index_task is not None:
                index_task.cancel()
                await asyncio.gather(index_task, return_exceptions=True)
            if app.state.notes is not None:
                await app.state.notes.close()
            if provider is not None:
                await provider.close()
    else:
        yield


class Planner:
    def __init__(self, mode, provider):
        from app.graph import categories, discovery

        self.mode = mode
        self.gate = CallGate() if provider is not None else None
        self.local = {CategoryRequest: categories.build_graph(None),
                      DiscoveryRequest: discovery.build_graph(None)}
        if provider is not None:
            self.online = {CategoryRequest: categories.build_graph(provider),
                           DiscoveryRequest: discovery.build_graph(provider)}

    async def run(self, request: CategoryRequest | DiscoveryRequest, started: float):
        from langsmith import tracing_context
        from app.graph.categories import Meter, PUBLIC
        from app.models.deepseek import failure_reason

        meter = Meter()
        inputs = {"question": request.question, "meter": meter}
        use_model = self.mode in ("deepseek", "simulation")
        if isinstance(request, DiscoveryRequest):
            # Reject private/unknown terms before any egress. The same trusted
            # constraints validate the model answer and bound a local fallback.
            try:
                inputs["expected"] = extract(request.question)
            except ValueError:
                return error(400, "invalid_request")
            if inputs["expected"]["intent"] == "clarify":
                use_model = False
        elif not PUBLIC.fullmatch(request.question):
            return error(400, "invalid_request")

        # Deduct body read time and reserve 50 ms for the hop back to Java.
        deadline = started + request.remainingMs / 1000 - 0.05
        remaining = deadline - time.monotonic()
        if remaining < 0.1:
            return error(503, "unavailable")

        async def invoke(graphs, budget):
            if budget <= 0:
                raise TimeoutError
            async with asyncio.timeout(budget):
                with tracing_context(enabled=False):
                    state = await graphs[type(request)].ainvoke(inputs, config={"recursion_limit": 4})
                return validate_reply(request, {"requestId": request.requestId, **state["result"]})

        status = "unavailable"
        reason = None
        try:
            if use_model:
                reason = self.gate.acquire(time.monotonic()) if self.gate else "missing_key"
                if reason is None:
                    success = False
                    try:
                        # On short requests the SDK timeout and task cancellation
                        # can use most of a 1/4 reserve. Keep up to 80 ms for the
                        # local graph even when the model is slow.
                        reserve = min(0.25, max(0.08, remaining / 4))
                        budget = min(5.5, remaining - reserve)
                        response = await invoke(self.online, budget)
                        success = True
                        status = "clarify" if response.intent == "clarify" else "ok"
                        return response
                    except Exception as exc:
                        reason = failure_reason(exc)
                    finally:
                        self.gate.release(time.monotonic(), success, reason)

            # No second model call or reuse of provider output. This graph has
            # no provider and handles only the request admitted above.
            response = await invoke(self.local, deadline - time.monotonic())
            status = "fallback" if reason else ("clarify" if response.intent == "clarify" else "ok")
            return response
        except Exception:
            # Fail closed if even local validation or the overall deadline fails.
            return error(503, "unavailable")
        finally:
            print(json.dumps({
                "event": "agent.plan", "mode": self.mode, "status": status,
                "reason": reason, "requestId": request.requestId, "modelCalls": meter.calls,
                "elapsedMs": round((time.monotonic() - started) * 1000),
                "promptTokens": meter.usage.prompt, "completionTokens": meter.usage.completion,
                "cacheHitTokens": meter.usage.cached,
            }, separators=(",", ":")), flush=True)
