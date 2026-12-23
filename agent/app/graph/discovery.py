"""A single ephemeral planning graph. No business tools or persisted checkpoints."""
from typing import TypedDict

from langgraph.graph import END, START, StateGraph

from app.graph.categories import Meter
from app.models.deepseek import DeepSeek, arguments, usage
from app.prompts.discovery import TOOL_NAME
from app.schemas.protocol import DiscoveryDelta


class State(TypedDict, total=False):
    question: str
    meter: Meter
    expected: dict
    candidate: dict
    result: dict


def _normalize(value: dict):
    # Treat clear and feature lists as sets only after rejecting duplicates and type coercions.
    delta = DiscoveryDelta.model_validate(value).model_dump(exclude_unset=True)
    delta["clear"].sort()
    if features := delta["set"].get("preferences"):
        features.sort(key=lambda item: item["feature"])
    return delta


def build_graph(provider: DeepSeek | None):
    async def plan(state: State):
        if provider is None or state["expected"]["intent"] == "clarify":
            return {"candidate": state["expected"]}
        meter = state["meter"]
        meter.calls += 1
        payload = await provider.discover(state["question"])
        meter.usage = usage(payload.get("usage"))
        return {"candidate": arguments(payload, TOOL_NAME)}

    def validate(state: State):
        candidate = state["candidate"]
        expected = state["expected"]
        if expected["intent"] == "clarify":
            return {"result": expected}
        if candidate == {"intent": "clarify", "set": {}, "clear": []}:
            return {"result": {"intent": "clarify", "reason": "unsupported"}}
        if _normalize(candidate) != _normalize(expected):
            raise ValueError("completion differs from public constraints")
        # Never return provider text or metadata. Restore the order from the question.
        return {"result": expected}

    graph = StateGraph(State)
    graph.add_node("plan", plan)
    graph.add_node("validate", validate)
    graph.add_edge(START, "plan")
    graph.add_edge("plan", "validate")
    graph.add_edge("validate", END)
    return graph.compile()
