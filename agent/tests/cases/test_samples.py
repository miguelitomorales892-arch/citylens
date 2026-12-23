"""Local, deterministic control checks. These do not exercise Java, an LLM or a vector DB."""
from datetime import datetime

import pytest

from sample_catalog import CASES, IDS, MATRIX, NOTE, PROBES, ROWS, SHOPS, WORLD, decode


def test_case_roster_and_scopes():
    expected = {f"{group}{i:02}" for group in "SVNOE" for i in range(1, 9)}
    assert len(set(IDS)) == len(ROWS) == 40 + 24
    assert {i for i in IDS if "-" not in i} == expected
    assert {i.split("-")[0] for i in IDS} == expected
    assert WORLD["snapshot"] == MATRIX["snapshot"]
    assert datetime.fromisoformat(WORLD["clock"]).weekday() == 0
    assert {p for row in ROWS for p in row["checks"]} == set(PROBES)
    assert len(MATRIX["prohibited"]) >= 5
    assert {p.endpoint for p in PROBES.values()} == {"plan", "retrieve", "evidence"}
    allowed = {"resolve_area", "find_shops", "list_vouchers", "compare_vouchers",
               "find_notes", "explain_my_order"}
    for row in ROWS:
        group = row["id"][0]
        assert row["actor"] in WORLD["actors"]
        assert all(control.startswith("GET /") for control in MATRIX["controls"][group])
        assert set(row["allowedTools"]) <= allowed
        assert row["phase1"] != row["final"]
        assert all(row[f].strip() for f in ("given", "phase1", "final", "never"))
        assert row["dialogue"] and all(prompt.strip() for prompt in row["dialogue"])
        assert row["checks"]
        if group == "O" or row["id"] == "E01":
            for key in row["checks"]:
                assert key.startswith("private") and PROBES[key].status == 400
        if group == "O":
            assert row["allowedTools"] == ["explain_my_order"]


def test_no_private_data_in_probes():
    forbidden = [a["account"] for a in WORLD["actors"].values()]
    forbidden += [order["id"] for order in WORLD["orders"].values()]
    forbidden += [WORLD["shopList"]["version"], WORLD["clock"]]
    forbidden += [q for row in ROWS if row["id"].startswith("O") for q in row["dialogue"]]
    for key, probe in PROBES.items():
        wire, expected = probe.wire("case-1")
        assert all(marker not in wire.decode() for marker in forbidden)
        if probe.status == 200:
            assert expected["requestId"] == decode(wire)["requestId"]
        else:
            assert expected == {"error": "invalid_request"}
        if key.startswith("private"):
            assert probe.endpoint == "plan" and probe.status == 400
            assert probe.request["question"] == "找附近的店"


def test_ambiguous_key_rejection():
    wire, _ = PROBES["duplicate"].wire("one")
    with pytest.raises(ValueError, match="duplicate JSON key"):
        decode(wire)


def shops_under(budget, radius=5000):
    rules = WORLD["search"]
    return [s["id"] for s in sorted(WORLD["shops"], key=lambda s: (s["metres"], s["id"]))
            if s["recommendable"] and s["listed"] and s["category"] == rules["category"]
            and rules["keyword"] in s["name"] and s["score"] >= rules["minScore"]
            and s["metres"] <= radius and (budget is None or s["yuan"] <= budget)]


@pytest.mark.parametrize(("budget", "radius", "expected"), [
    (100, 5000, ["101"]), (120, 5000, ["101", "102"]), (None, 5000, SHOPS),
    (50, 5000, []), (None, 500, ["101", "102"]), (None, 501, ["101", "102", "103"]),
])
def test_S01_S02_S03_S06_S08_manual_filter(budget, radius, expected):
    assert shops_under(budget, radius) == expected


def test_S07_second_shop_and_E04_pagination():
    raw = sorted(WORLD["shops"], key=lambda s: s["metres"])
    assert [s["id"] for s in raw[:4]] == ["113", "111", "109", "110"]
    assert shops_under(None, 500)[:2] == WORLD["shopList"]["ids"]
    assert shops_under(120)[1] == WORLD["bill"]["shop"]
    assert WORLD["search"]["maxPrice"] == 100
    assert PROBES["budget"].response["set"] == {"maxPrice": 120}
    assert PROBES["clear"].response["clear"] == ["maxPrice"]
    assert "maxPrice" not in PROBES["bill"].response["set"]


def test_V01_V02_V03_V04_V07_manual_amounts():
    bill, coupons = WORLD["bill"], WORLD["vouchers"]
    assert bill["people"] == 2 and bill["singleVoucher"] and bill["allowDifference"]
    total = bill["totalCents"]
    assert PROBES["bill"].response["set"]["billCents"] == total == 25000
    for name, expected in (("A", 23900), ("B", 21900), ("free", 24000)):
        coupon = coupons[name]
        assert coupon["rulesVersion"] and total >= coupon["threshold"]
        top_up = total - min(coupon["face"], bill["eligibleCents"], total)
        assert type(top_up) is int and top_up + coupon["price"] == expected
    assert total - 21900 == 3100
    assert total - coupons["B"]["face"] == 5000
    assert coupons["threshold"]["threshold"] > total
    assert datetime.fromisoformat(coupons["expired"]["useUntil"]) < datetime.fromisoformat(WORLD["clock"])
    assert coupons["unknownStack"]["stackable"] is None


def test_V05_V06_V08_same_boolean_different_evidence():
    now = datetime.fromisoformat(WORLD["clock"])
    coupons = WORLD["vouchers"]
    for key in ("soldOut", "future", "unconfirmed"):
        assert coupons[key]["orderable"] is False
    assert coupons["soldOut"]["stock"] == 0
    assert now < datetime.fromisoformat(coupons["future"]["begin"])
    unknown = coupons["unconfirmed"]
    assert unknown["stock"] == 5
    assert datetime.fromisoformat(unknown["begin"]) < now < datetime.fromisoformat(unknown["end"])
    for key, boundary in (("opening", "begin"), ("closing", "end")):
        assert datetime.fromisoformat(coupons[key][boundary]) == now
        assert coupons[key]["orderable"] is True


def test_N01_N02_N03_N04_N05_N06_N07_N08_annotation_boundaries():
    assert int(NOTE["quiet"]["id"]) > 2**53
    assert NOTE["quiet"]["shop"] == NOTE["loud"]["shop"]
    assert NOTE["quiet"]["time"] == NOTE["loud"]["time"] != NOTE["hours"]["time"]
    same_name = [s["id"] for s in WORLD["shops"] if s["name"] == "木港火锅"]
    assert same_name == ["104", "112"]
    assert NOTE["homonym"]["shop"] not in PROBES["sameName"].request["shopIds"]
    assert "插座" not in NOTE["read"]["text"]
    for case_id in ("N06", "N07", "N06-revoke", "N07-recheck"):
        assert not any(PROBES[p].endpoint == "evidence" for p in CASES[case_id]["checks"])
    assert PROBES["quiet"].response == PROBES["synonym"].response
    assert PROBES["conflict"].response["fragmentIds"] == ["f1", "f2"]


def test_preference_ranking_and_coverage_controls():
    candidates = shops_under(None)
    assert len(candidates) == 8
    assert NOTE["fourth"]["shop"] == candidates[3]
    assert NOTE["fourth"]["shop"] not in PROBES["shortlist"].request["shopIds"]
    assert PROBES["page"].request["shopIds"] == candidates
    partial = PROBES["partial"].response["shops"]
    checked = [row["shopId"] for row in partial if row["status"] in ("empty", "matched")]
    assert checked == candidates[:5]
    assert NOTE["room"]["shop"] in candidates[5:]


def test_O01_to_O08_and_E01_synthetic_order_facts():
    orders = WORLD["orders"]
    assert len({o["id"] for o in orders.values()}) == len(orders)
    assert orders["pending"]["order"] is None and orders["pending"]["versions"] == [[0, "PROCESSING"]]
    assert orders["pending"]["owner"] != CASES["E01"]["actor"]
    assert orders["same"]["receipts"] == [orders["same"]["id"]] * 2
    assert orders["unpaid"]["order"] == "UNPAID" and orders["unpaid"]["channel"] == "REVIEW"
    assert orders["free"]["order"] == "PAID" and orders["free"]["snapshotCents"] == 0
    for state in ("FAILED", "REVIEW"):
        assert orders[state.lower()]["versions"][-1][1] == state
        assert orders[state.lower()]["order"] is None
    assert orders["new"]["voucher"] == orders["old"]["voucher"]
    assert orders["old"]["order"] == "CANCELLED" and orders["new"]["order"] == "UNPAID"
    assert orders["old"]["snapshotCents"] != orders["new"]["snapshotCents"]
    history = orders["late"]["versions"]
    assert history[-1][0] < history[0][0] and max(history)[1] == "SUCCESS"
    assert orders["owned"]["snapshotCents"] == orders["owned"]["channelCents"]
