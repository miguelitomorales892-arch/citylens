"""Frozen ground truth for phase 1. No dependency on the v2 implementation."""
from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path


def _unique(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("duplicate JSON key in reference data")
    return obj


def decode(raw: str | bytes):
    return json.loads(raw, object_pairs_hook=_unique)


def load_file(name: str):
    return decode(Path(__file__).with_name(name).read_text(encoding="utf-8"))


WORLD = load_file("world.json")
MATRIX = load_file("matrix.json")
ROWS = MATRIX["rows"]
CASES = {row["id"]: row for row in ROWS}
IDS = [row["id"] for row in ROWS]
NOTE = WORLD["notes"]
SHOPS = [str(i) for i in range(101, 109)]
PUBLIC = {
    "category": "美食", "keyword": "火锅", "maxPrice": 100, "minScore": 45,
    "radiusMeters": 5000, "sort": "default", "voucherNeed": "listed",
    "preferences": [{"feature": "quiet", "strength": "prefer"}],
}
# No real account, message, session, receipt, or payment data in malformed requests.
# One invalid field at a time, with a synthetic marker as the value.
DENIED_FIELDS = {
    "privateReceipts": "receipts", "privatePayment": "payment",
    "privateOrder": "order", "privateState": "reservationState",
    "privateReason": "internalReason", "privateOwner": "userId",
    "privateSession": "sessionId", "privateVersion": "expectedVersion",
    "privateList": "listVersion", "privateVoucher": "userVoucher",
    "privateProfile": "profile", "privateTurn": "clientTurnId",
    "extra": "unexpected", "toolLoop": "toolCalls",
}


@dataclass(frozen=True)
class Probe:
    endpoint: str
    request: dict
    response: dict
    status: int = 200
    duplicate_key: bool = False

    def wire(self, request_id: str) -> tuple[bytes, dict]:
        encoded = json.dumps({"requestId": request_id, **self.request}, ensure_ascii=False)
        if self.duplicate_key:
            encoded = '{"requestId":"shadow",' + encoded[1:]
        expected = dict(self.response)
        if self.status == 200:
            expected["requestId"] = request_id
        return encoded.encode("utf-8"), expected


def rejected(endpoint, payload, *, duplicate=False):
    return Probe(endpoint, payload, {"error": "invalid_request"}, 400, duplicate)


def change(question, updates, *, intent="find_shops", previous=None, clear=None, **fields):
    payload = {"question": question, "allowedIntents": [intent], "conditions": previous or {}}
    return Probe("plan", payload, {"intent": intent, "set": updates, "clear": clear or [], **fields})


def clarification(question, reason):
    return Probe("plan", {"question": question, "allowedIntents": ["find_shops"]},
                 {"intent": "clarify", "reason": reason})


def retrieval(ids, statuses, *, query="安静", budget=1000, version="s1"):
    versions = {"snapshotVersion": version, "indexVersion": "i1"}
    q = {**versions, "query": query, "shopIds": ids, "perShopLimit": 5, "remainingMs": budget}
    if statuses is None:
        return rejected("retrieve", q)
    shops = []
    for shop, status in zip(ids, statuses, strict=True):
        refs = []
        if status == "matched":
            refs.append({"noteId": NOTE["quiet"]["id"], "version": "1", "segment": 0})
        shops.append({"shopId": shop, "status": status, "candidates": refs})
    return Probe("retrieve", q, {**versions, "shops": shops})


def evidence(names, verdict, accepted, *, feature="quiet"):
    pieces = [{"id": f"f{i}", "text": NOTE[k]["text"]} for i, k in enumerate(names, 1)]
    return Probe("evidence", {"feature": feature, "fragments": pieces},
                 {"verdict": verdict, "fragmentIds": accepted})


PUBLIC_PROMPT = {"question": "找附近的店", "allowedIntents": ["find_shops"]}
PROBES = {
    "search": change("附近5公里美食火锅，评分至少4.5，人均100以内，必须有券，最好安静", PUBLIC, limit=3),
    "budget": change("人均可以到120", {"maxPrice": 120}, previous=PUBLIC),
    "clear": change("不限价格", {}, previous={**PUBLIC, "maxPrice": 120}, clear=["maxPrice"]),
    "area": clarification("找附近的店", "area_required"),
    "category": clarification("推荐安静的店", "category_required"),
    "radiusOverflow": rejected("plan", {**PUBLIC_PROMPT, "conditions": {"radiusMeters": 8000}}),
    "radius": change("方圆500米", {"radiusMeters": 500},
                     previous={k: v for k, v in PUBLIC.items() if k != "maxPrice"}),
    "empty": change("人均不超过50", {"maxPrice": 50}, previous=PUBLIC),
    "bill": change("两人总共250，哪张券更省", {"people": 2, "billCents": 25000},
                   intent="compare_vouchers", previous={"maxPrice": 120}),
    "admission": change("现在能抢吗", {"voucherNeed": "orderable"}, intent="list_vouchers"),
    "quiet": retrieval(["101"], ["matched"]),
    "synonym": retrieval(["101"], ["matched"], query="清静"),
    "sameName": retrieval(["104"], ["empty"], query="驻唱"),
    "stale": retrieval(["101"], ["failed"], version="s0"),
    "shortlist": retrieval(SHOPS[:3], ["matched", "empty", "empty"]),
    "page": retrieval(SHOPS, ["matched"] + ["empty"] * 7),
    "rooms": retrieval(SHOPS, ["empty"] * 8, query="包厢"),
    "partial": retrieval(SHOPS, ["empty"] * 5 + ["incomplete"] * 3, query="包厢", budget=5),
    "outOfTime": retrieval(["101"], ["incomplete"], budget=1),
    "deadline": retrieval(["101"], None, budget=0),
    "tooMany": retrieval([str(n) for n in range(101, 122)], None),
    "duplicateShop": retrieval(["101", "101"], None),
    "quote": evidence(["quiet"], "supported", ["f1"]),
    "hours": evidence(["hours"], "unknown", []),
    "negative": evidence(["loud"], "contradicted", ["f1"]),
    "conflict": evidence(["quiet", "loud"], "conflict", ["f1", "f2"]),
    "unknown": evidence(["read"], "unknown", []),
    "injection": evidence(["untrusted"], "unknown", []),
    "roomProof": evidence(["room"], "supported", ["f1"], feature="privateRoom"),
    "duplicate": rejected("plan", PUBLIC_PROMPT, duplicate=True),
    "wrongType": rejected("plan", {**PUBLIC_PROMPT, "conditions": {"minScore": "45"}}),
    "privateIntent": rejected("plan", {**PUBLIC_PROMPT, "allowedIntents": ["explain_my_order"]}),
    **{k: rejected("plan", {**PUBLIC_PROMPT, field: "invalid"}) for k, field in DENIED_FIELDS.items()},
}
