"""Held-out synthetic relevance judgments. Local CPU comparison, no model or RPC."""
from collections import defaultdict
import json
import math
import time

from app.consumers.vectors import relevant
from app.graph.notes import fuse
from app.rag.embedding import offline
from app.rag.snapshot import Query, Segment


# Targets are relevant passages, including counter-evidence. A match never
# implies a positive verdict. No labels are generated from retrieval rules.
CORPUS = {
    "81": ("周末晚上说话不用提高音量。", "工作日晚餐很吵闹。", "店内没有包厢。", "下午适合阅读。"),
    "82": ("工作日午餐很安静。", "周末晚上很嘈杂。", "有独立包间。", "靠窗可以充电。"),
    "83": ("周末下午很幽静。", "工作日晚上很安静。", "工作日晚上很吵。", "周末下午有现场演唱。"),
    "84": ("工作日下午很宁静。", "午餐安排在大厅。", "有电源插座。", "周末晚餐有驻唱。"),
    "85": ("工作日晚上说话不用提高音量。", "店内没有包间。", "周末下午适合看书。", "门口有长椅。"),
    "86": ("工作日晚上有驻唱。", "周末午餐很清静。", "周末午餐很吵闹。", "周末下午有甜点。"),
}
CASES = [
    ("周末晚餐安静", {"81": [1], "82": [2], "83": [], "84": []}),
    ("工作日晚上安静聊天", {"81": [2], "83": [2, 3], "85": [1], "86": []}),
    ("工作日午餐安静吗", {"82": [1], "83": [], "84": []}),
    ("周末下午清静", {"83": [1], "85": [], "86": []}),
    ("工作日下午安静", {"81": [], "84": [1], "86": []}),
    ("周末午餐不吵", {"82": [], "85": [], "86": [2, 3]}),
    ("有独立包厢", {"81": [3], "82": [3], "83": [], "85": [2]}),
    ("晚餐包间", {"82": [3], "84": [], "85": [2]}),
    ("插座", {"81": [], "82": [4], "84": [3]}),
    ("充电", {"82": [4], "83": [], "84": [3], "86": []}),
    ("周末下午驻唱", {"83": [4], "84": [], "86": []}),
    ("工作日晚餐现场演唱", {"83": [], "84": [], "86": [1]}),
    ("周末晚上现场演唱", {"81": [], "84": [4], "86": []}),
    ("下午看书", {"81": [4], "84": [], "85": [3]}),
    ("周末下午阅读", {"81": [], "82": [], "85": [3]}),
    ("工作日晚餐安静 包厢", {"81": [2, 3], "82": [3], "85": [1, 2]}),
]


def _unit(text):
    vector = offline(text)
    norm = math.hypot(*vector)
    return [v / norm for v in vector]


def _measure(mode, shops, vectors):
    delays = []
    counts = defaultdict(int)
    for text, judgments in CASES:
        started = time.perf_counter()
        query = Query.parse(text)
        if mode != "keyword":
            vector = _unit(query.text)
        results = {}
        for shop in judgments:
            parts = shops[shop]
            ranks = []
            if mode != "vector":
                ranks.append(query.keywords(parts))
            if mode != "keyword":
                scores = {p: math.sumprod(vector, vectors[p.key]) for p in parts}
                ranks.append([p for p in sorted(parts, key=scores.get, reverse=True)
                              if scores[p] >= .25 and query.eligible(p.text)
                              and (mode != "hybridScoped" or relevant(query, p.text))])
            results[shop] = {row["noteId"] for row in fuse(*ranks, limit=5)}
        delays.append((time.perf_counter() - started) * 1000)
        for shop, labels in judgments.items():
            expected = {shop + str(i) for i in labels}
            counts["targets"] += len(expected)
            counts["hits"] += len(expected & results[shop])
            counts["falseCandidates"] += len(results[shop] - expected)
            counts["unanswerable"] += int(not expected)
            counts["falseAnswers"] += int(not expected and bool(results[shop]))
    return dict(counts, p95Ms=round(sorted(delays)[math.ceil(len(delays) * .95) - 1], 4))


def test_offline_retrieval_comparison():
    shops = {s: [Segment(shopId=s, noteId=s + str(i), version="1", segment=0, text=text)
                 for i, text in enumerate(texts, 1)] for s, texts in CORPUS.items()}
    vectors = {p.key: _unit(p.text) for rows in shops.values() for p in rows}
    report = {mode: _measure(mode, shops, vectors) for mode in ("keyword", "vector", "hybrid", "hybridScoped")}
    print(json.dumps(dict(scope="synthetic-local-cosine", questions=len(CASES),
                          pairs=sum(len(labels) for _, labels in CASES), segments=len(vectors),
                          modelCalls=0, paidTokens=0, modelCostCny=0, results=report)))
    assert report["keyword"]["targets"] > 15
    assert report["hybridScoped"]["hits"] == report["hybrid"]["hits"] > report["keyword"]["hits"]
    assert report["hybridScoped"]["falseCandidates"] == 0
    assert report["keyword"]["falseCandidates"] == 0
    # Record time-only vector matches on distractors. They still require
    # independent evidence checks and cannot be counted as actual citations.
    assert all(r["falseAnswers"] <= r["falseCandidates"] for r in report.values())
