"""Scope, retrieve and fuse rankings independently for every requested shop."""
from collections import defaultdict
import time
from typing import TypedDict

from langgraph.graph import END, START, StateGraph

from app.rag.embedding import Meter, Unavailable
from app.rag.snapshot import Query, Snapshot
from app.schemas.protocol import RetrieveRequest


class State(TypedDict, total=False):
    request: RetrieveRequest
    query: Query
    deadline: float
    mode: str
    meter: Meter
    reason: str
    keywords: dict
    vectors: dict
    shops: list


def fuse(*rankings, limit):
    """RRF per segment. Do not count the same note twice against the shop's quota."""
    weights = defaultdict(float)
    for ranking in rankings:
        for rank, part in enumerate(ranking, 1):
            weights[part] += 1 / (60 + rank)
    notes = {}
    for part in sorted(weights, key=lambda p: (-weights[p], p.key)):
        notes.setdefault(part.noteId, part.candidate())
        if len(notes) == limit:
            break
    return list(notes.values())


def build_graph(snapshot: Snapshot, search):
    async def keywords(state: State):
        query = state["query"]
        results = {}
        for shop in state["request"].shopIds:
            if time.monotonic() >= state["deadline"]:
                break
            results[shop] = query.keywords(snapshot.shops.get(shop, ()))
        return {"keywords": results}

    async def vectors(state: State):
        request, query = state["request"], state["query"]
        try:
            result = await search(request.shopIds, query.text, state["meter"], state["deadline"])
        except Unavailable as exc:
            return {"mode": "keyword", "reason": str(exc)}
        # Discard an out-of-period passage even when its cosine score is high.
        ranked = {shop: [p for p, score in result[shop] if query.eligible(p.text) and score >= 0.25]
                  for shop in request.shopIds}
        return {"vectors": ranked}

    async def assemble(state: State):
        request, mode = state["request"], state["mode"]
        shops = []
        for shop in request.shopIds:
            candidates = []
            if shop not in state["keywords"]:
                status = "incomplete"
            else:
                methods = ("keywords", "vectors") if mode == "hybrid" else (mode + "s",)
                candidates = fuse(*(state[m][shop] for m in methods), limit=request.perShopLimit)
                status = "matched" if candidates else "empty"
            shops.append(dict(shopId=shop, status=status, candidates=candidates))
        return {"shops": shops}

    graph = StateGraph(State)
    graph.add_node("lexical", keywords)
    graph.add_node("semantic", vectors)
    graph.add_node("assemble", assemble)
    graph.add_edge(START, "lexical")
    graph.add_conditional_edges("lexical", lambda s: "assemble" if s["mode"] == "keyword" else "semantic")
    graph.add_edge("semantic", "assemble")
    graph.add_edge("assemble", END)
    return graph.compile()
