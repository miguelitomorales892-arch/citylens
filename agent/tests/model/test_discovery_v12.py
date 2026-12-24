"""Agent 1.2 additions to the frozen public-turn regression suite."""
import json

import httpx
import pytest
from fastapi.testclient import TestClient
from pydantic import ValidationError

from app.main import app
from app.models import deepseek
from app.prompts.discovery import TOOL_NAME
from app.schemas.discovery import extract
from app.schemas.protocol import DiscoveryDelta

QUIET = {"feature": "quiet", "strength": "prefer"}
ROOM = {"feature": "privateRoom", "strength": "required"}


@pytest.mark.parametrize("question,fields", [
    ("今晚九点还能吃饭，最好安静", {"visitDay": "today", "visitTime": "21:00", "scene": "dinner",
                             "preferences": [QUIET]}),
    ("晚上九点营业，最好安静", {"visitTime": "21:00", "preferences": [QUIET]}),
    ("晚九点安静聊天", {"visitTime": "21:00", "preferences": [QUIET], "scene": "chat"}),
    ("明晚九点半吃饭", {"visitDay": "tomorrow", "visitTime": "21:30", "scene": "dinner"}),
    ("明天上午十点在咖啡店办公", {"visitDay": "tomorrow", "visitTime": "10:00", "scene": "work",
                         "category": "咖啡"}),
    ("周末21:15吃饭", {"visitDay": "special", "visitTime": "21:15", "scene": "dinner"}),
    ("节假日00：30营业", {"visitDay": "special", "visitTime": "00:30"}),
    ("23点半营业", {"visitTime": "23:30"}),
    ("今晚吃饭", {"visitDay": "today", "scene": "dinner"}),
    ("朋友聊天", {"scene": "chat"}),
    ("多人聚餐", {"scene": "group"}),
    ("一起办公", {"scene": "work"}),
    ("必须有包厢", {"preferences": [ROOM]}),
    ("多人聚餐，必须有包厢", {"scene": "group", "preferences": [ROOM]}),
    ("可以看书，有插座吗", {"scene": "work", "facility": "socket"}),
    ("咖啡店办公，必须有Wi-Fi", {"category": "咖啡", "scene": "work", "facility": "wifi",
                        "facilityRequired": True}),
    ("想办公，有插座和无线网吗", {"scene": "work", "facility": "both"}),
    ("必须有插座，必须有无线网", {"facility": "both", "facilityRequired": True}),
    ("1 公里内的美食，人均 50 元以内，必须有包厢", {"category": "美食", "radiusMeters": 1000,
                                     "maxPrice": 50, "preferences": [ROOM]}),
    ("1公里内的美食，人均50元，全部锁定", {"category": "美食", "radiusMeters": 1000,
                                 "maxPrice": 50, "lockPrice": True, "lockRadius": True}),
    ("预算和距离都锁定", {"lockPrice": True, "lockRadius": True}),
    ("锁定预算", {"lockPrice": True}),
    ("距离不变", {"lockRadius": True}),
    ("距离必须在1公里内", {"radiusMeters": 1000, "lockRadius": True}),
    ("人均必须不超过50元", {"maxPrice": 50, "lockPrice": True}),
    ("必须在500米内的美食，人均不超过60元", {"category": "美食", "radiusMeters": 500,
                               "lockRadius": True, "maxPrice": 60}),
    ("距离不超过1公里，人均50元以内", {"radiusMeters": 1000, "maxPrice": 50}),
    ("美食，人均不能超过80元，距离必须在1公里内", {"category": "美食", "maxPrice": 80,
                                         "radiusMeters": 1000, "lockPrice": True, "lockRadius": True}),
    ("预算可以调整", {"lockPrice": False}),
    ("多人聚餐，人均预算300元", {"scene": "group", "maxPrice": 300}),
])
def test_public_scene_changes_only(question, fields):
    plan = extract(question)
    assert plan == {"intent": "find_shops", "set": fields, "clear": []}
    assert DiscoveryDelta.model_validate(plan).model_dump(exclude_unset=True) == plan


@pytest.mark.parametrize("question,clear", [
    ("取消场景", ["scene"]), ("不限时间", ["visitTime", "visitDay"]),
    ("不要求插座", ["facility.socket"]), ("取消插座要求", ["facility.socket"]),
    ("不要求 Wi-Fi", ["facility.wifi"]), ("不需要有无线网了", ["facility.wifi"]),
    ("取消wifi要求", ["facility.wifi"]), ("取消设施要求", ["facility"]),
    ("不要求插座，不要求无线网", ["facility.socket", "facility.wifi"]),
    ("解锁预算", ["lockPrice"]), ("取消距离锁定", ["lockRadius"]),
])
def test_clear_is_explicit(question, clear):
    plan = extract(question)
    assert plan == {"intent": "find_shops", "set": {}, "clear": clear}
    DiscoveryDelta.model_validate(plan)


@pytest.mark.parametrize("question,reason", [
    ("多人聚餐，预算300元", "budget_scope"), ("找地方办公，50元", "budget_scope"),
    ("晚上9点，晚上10点吃饭", "time_scope"), ("九点吃饭", "time_scope"),
    ("明天23:60营业", "time_scope"), ("24:00营业", "time_scope"),
    ("晚上1点吃饭", "time_scope"), ("下午9点聚餐", "time_scope"),
    ("凌晨十点办公", "time_scope"), ("上午21:30营业", "time_scope"),
    ("今晚，上午九点聊天", "time_scope"),
    ("今晚九点，明天晚上九点", "time_scope"), ("取消预算，预算锁定", "unsupported"),
    ("全部锁定，预算可以调整", "unsupported"),
    ("人均必须不超过50元，解锁预算", "unsupported"),
    ("多人聚餐，取消包厢要求，必须有包厢", "unsupported"),
    ("必须有插座，不要求插座", "unsupported"),
    ("不要求无线网，必须有无线网", "unsupported"),
])
def test_unresolved_changes_do_not_guess(question, reason):
    assert extract(question) == {"intent": "clarify", "reason": reason}


def test_chat_with_explicit_count_and_clock():
    assert extract("今晚九点，想找一家安静的店聊天") == {
        "intent": "find_shops", "limit": 1, "clear": [],
        "set": {"scene": "chat", "visitDay": "today", "visitTime": "21:00",
                "recommend": False, "preferences": [QUIET]},
    }


@pytest.mark.parametrize("fields", [
    {"visitTime": "24:00"}, {"visitTime": "21:61"}, {"visitTime": "8:05"}, {"visitTime": 2300},
    {"visitDay": "2027-01-20"}, {"scene": "pay"}, {"lockPrice": 1}, {"lockRadius": "true"},
    {"facility": "reserved"}, {"facilityRequired": True}, {"scene": "chat", "slots": 2},
])
def test_public_schema_rejects_invalid_additions(fields):
    with pytest.raises(ValidationError):
        DiscoveryDelta.model_validate({"intent": "find_shops", "set": fields, "clear": []})


@pytest.mark.parametrize("key", ["facility.socket", "facility.wifi", "facility.both"])
def test_facility_clear_cannot_overlap_a_set_or_invent_a_target(key):
    with pytest.raises(ValidationError):
        DiscoveryDelta.model_validate({"intent": "find_shops", "set": {"facility": "both"},
                                       "clear": [key]})


def test_scene_planning_egress_and_model_drift(monkeypatch):
    calls = []
    monkeypatch.setenv("CITYLENS_AGENT_TOKEN", "local-scenes-test")
    monkeypatch.setenv("CITYLENS_AGENT_MODE", "simulation")
    monkeypatch.delenv("LLM_API_KEY", raising=False)
    monkeypatch.delenv("LLM_API_KEY_FILE", raising=False)
    question = "今晚九点还能吃饭，最好安静"

    async def respond(request):
        calls.append(json.loads(request.content))
        changed = extract(question)
        changed["set"]["preferences"][0]["strength"] = "required"
        tool = {"type": "function", "function": {"name": TOOL_NAME, "arguments": json.dumps(changed)}}
        msg = {"role": "assistant", "content": None, "tool_calls": [tool]}
        return httpx.Response(200, json={"choices": [{"message": msg, "finish_reason": "tool_calls"}],
                                         "usage": {"prompt_tokens": 80, "completion_tokens": 24}})

    monkeypatch.setattr(deepseek, "transport", lambda: httpx.MockTransport(respond))
    payload = {"requestId": "step-marker", "conditions": {}, "allowedIntents": ["find_shops"],
               "remainingMs": 6500}
    with TestClient(app, headers={"Authorization": "Bearer local-scenes-test"}) as client:
        def send(text):
            return client.post("/v2/agent/plan", json={**payload, "question": text})

        for bad in ("九点查订单", "今晚办公18800000000", "有插座吗，支付", "多人聚餐，30.25,120.1",
                    "23:30吃饭token=secret", "美食21:00，住址", "明天9点抢券"):
            assert send(bad).status_code == 400
        assert send("多人聚餐，预算300").json()["reason"] == "budget_scope"
        assert send("晚上9点，22:00").json()["reason"] == "time_scope"
        assert calls == []
        assert send(question).json() == {"requestId": "step-marker", **extract(question)}
    assert len(calls) == 1
    assert calls[0]["messages"][1] == {"role": "user", "content": question}
    assert "step-marker" not in str(calls[0])
