"""Short-lived DAG. Neither a checkpointer nor cross-session memory is attached."""
import re
from dataclasses import dataclass
from typing import TypedDict

from langgraph.graph import END, START, StateGraph

from app.models.deepseek import DeepSeek, Usage, decision, usage

# Mirror Java's public allowlist. An unrecognised string never reaches the model.
PUBLIC = re.compile(
    r"(?:请问|请|帮我|我想|想|给我|麻烦)?(?:看看|看下|看一下|查看|查询|查查|列出|显示|了解|知道|找找)?"
    r"(?:有|都有哪些|有哪些|有什么|哪些|什么|全部|所有|全部的|所有的)?(?:店铺|商铺|店家|商家|门店|商店|商户)?"
    r"(?:分类|类别|类型|种类)(?:列表|都有哪些|有哪些|有什么|是什么|都有啥|有啥|有哪些呢|呢|吧|吗)?[？?！!。]?"
)


@dataclass
class Meter:
    calls: int = 0
    usage: Usage = Usage()


class State(TypedDict, total=False):
    question: str
    meter: Meter
    intent: str
    result: dict


def build_graph(provider: DeepSeek | None):
    async def classify(state: State):
        if provider is None:
            return {"intent": "list_categories"}
        meter = state["meter"]
        meter.calls += 1
        payload = await provider.classify(state["question"])
        meter.usage = usage(payload.get("usage"))
        return {"intent": decision(payload)}

    async def categories(_state: State):
        return {"result": {"intent": "list_categories", "set": {}, "clear": []}}

    async def clarify(_state: State):
        return {"result": {"intent": "clarify", "reason": "unsupported"}}

    graph = StateGraph(State)
    graph.add_node("classify", classify)
    graph.add_node("categories", categories)
    graph.add_node("clarify", clarify)
    graph.add_edge(START, "classify")
    graph.add_conditional_edges("classify", lambda state: state["intent"],
                                {"list_categories": "categories", "clarify": "clarify"})
    graph.add_edge("categories", END)
    graph.add_edge("clarify", END)
    return graph.compile()
