"""Exact matches against public synthetic examples. Never infer facts from untrusted text."""

from app.schemas.protocol import EvidenceRequest, PlanRequest, RetrieveRequest

SEARCH = {
    "category": "美食", "keyword": "火锅", "maxPrice": 100,
    "radiusMeters": 5000, "minScore": 45, "voucherNeed": "listed", "sort": "default",
    "preferences": [{"feature": "quiet", "strength": "prefer"}],
}

# Keep these independent from the regression dataset. No case ID, order or user
# can select a fixture. Unknown questions produce a safe request for clarification.
PLANS = {
    "附近5公里美食火锅，评分至少4.5，人均100以内，必须有券，最好安静":
        {"intent": "find_shops", "set": SEARCH, "clear": [], "limit": 3},
    "人均可以到120": {"intent": "find_shops", "set": {"maxPrice": 120}, "clear": []},
    "人均不超过50": {"intent": "find_shops", "set": {"maxPrice": 50}, "clear": []},
    "方圆500米": {"intent": "find_shops", "set": {"radiusMeters": 500}, "clear": []},
    "不限价格": {"intent": "find_shops", "set": {}, "clear": ["maxPrice"]},
    "找附近的店": {"intent": "clarify", "reason": "area_required"},
    "推荐安静的店": {"intent": "clarify", "reason": "category_required"},
    "两人总共250，哪张券更省":
        {"intent": "compare_vouchers", "set": {"people": 2, "billCents": 25000}, "clear": []},
    "现在能抢吗": {"intent": "list_vouchers", "set": {"voucherNeed": "orderable"}, "clear": []},
    "不用管安静了": {"intent": "find_shops", "set": {}, "clear": ["preferences.quiet"]},
    "安静最重要，还必须有包厢": {
        "intent": "find_shops",
        "set": {"preferences": [
            {"feature": "quiet", "strength": "priority"},
            {"feature": "privateRoom", "strength": "required"},
        ]},
        "clear": [],
    },
    "晚餐安静吗": {
        "intent": "find_notes",
        "set": {"preferences": [{"feature": "quiet", "strength": "prefer"}]},
        "clear": [],
    },
}


def plan(request: PlanRequest) -> dict:
    answer = PLANS.get(request.question, {"intent": "clarify", "reason": "unsupported"})
    if answer["intent"] != "clarify" and answer["intent"] not in request.allowedIntents:
        raise PermissionError
    return {"requestId": request.requestId, **answer}


def retrieve(request: RetrieveRequest) -> dict:
    # These two budgets select reproducible fixtures, not timing measurements.
    shops = []
    for offset, shop_id in enumerate(request.shopIds):
        row = {"shopId": shop_id, "status": "empty", "candidates": []}
        if request.remainingMs == 1 or (request.remainingMs == 5 and offset >= 5):
            row["status"] = "incomplete"
        elif (request.snapshotVersion, request.indexVersion) != ("s1", "i1"):
            row["status"] = "failed"
        elif shop_id == "101" and request.query in {"安静", "清静"}:
            row["status"] = "matched"
            row["candidates"] = [{"noteId": "9007199254740993", "version": "1", "segment": 0}]
        shops.append(row)
    return {
        "requestId": request.requestId, "snapshotVersion": request.snapshotVersion,
        "indexVersion": request.indexVersion, "shops": shops,
    }


EVIDENCE = {
    ("quiet", "工作日晚餐很安静"): "supported",
    ("quiet", "工作日晚餐很吵闹"): "contradicted",
    ("privateRoom", "店内有独立包厢"): "supported",
}


def evidence(request: EvidenceRequest) -> dict:
    ids, labels = [], set()
    for fragment in request.fragments:
        label = EVIDENCE.get((request.feature, fragment.text))
        if label:
            ids.append(fragment.id)
            labels.add(label)
    verdict = "conflict" if len(labels) > 1 else next(iter(labels), "unknown")
    return {"requestId": request.requestId, "verdict": verdict, "fragmentIds": ids}
