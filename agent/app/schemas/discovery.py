"""Only short, fully tokenized public turns can reach the planning graph."""
import json
import re
from decimal import Decimal
from pathlib import Path

_SPEC = json.loads(Path(__file__).with_suffix(".json").read_text(encoding="utf-8"))
CATEGORIES = tuple(_SPEC["categories"])
AREAS = tuple(_SPEC["areas"])
KEYWORDS = _SPEC["keywords"]


def _compile(source):
    if source.startswith("@"):
        source = "|".join(map(re.escape, sorted(_SPEC[source[1:]], key=len, reverse=True)))
    return re.compile(source)


_RULES = [(label, _compile(source)) for label, source in _SPEC["rules"]]
_NUMBERS = dict(zip("一二三四五六七八九十", range(1, 11))) | {"两": 2}
_HOURS = _NUMBERS | {"零": 0, "二十": 20}
_HOURS.update({prefix + digit: base + n for prefix, base in (("十", 10), ("二十", 20))
               for n, digit in enumerate("一二三四五六七八九", 1)})
_STRENGTH = {"最重要": "priority", "优先": "priority", "必须": "required", "一定要": "required",
             "要求": "required", "必须有": "required"}
_LOCKED = re.compile("必须|一定要|限定|不能超过|不可超过")
_EVENING = ("今晚", "明晚", "晚", "晚间", "晚上")


def scan(question: str):
    """Consume all input or reject the entire turn. No arbitrary names, numbers or free text."""
    if not 1 <= len(question) <= 160:
        raise ValueError("invalid length")
    text = question.replace(" ", "").replace("　", "")
    pos = 0
    tokens = []
    while pos < len(text):
        for action, pattern in _RULES:
            if match := pattern.match(text, pos):
                if action != "filler":
                    tokens.append((action, match))
                pos = match.end()
                break
        else:
            raise ValueError("unknown token")
    if not tokens:
        raise ValueError("missing search term")
    return tokens


def _clock(match):
    """Normalize a stated clock reading only. Calendar resolution belongs to Java."""
    period, raw, numeric, spoken = match.groups()
    hour = int(raw) if raw.isdigit() else _HOURS.get(raw, 24)
    if numeric is not None:
        minute = int(numeric)
    elif spoken == "半":
        minute = 30
    elif spoken and "十" in spoken:
        tens, units = spoken[:-1].split("十")
        minute = _NUMBERS[tens] * 10 + _NUMBERS.get(units, 0)
    else:
        minute = int(spoken.rstrip("分")) if spoken else 0
    if hour >= 24 or minute >= 60:
        return None
    if period in _EVENING or period == "下午":
        if 0 < hour < 12:
            hour += 12
        # A conflicting modifier is not a license to turn “晚上1点” into 13:00.
        window = range(13, 19) if period == "下午" else range(17, 24)
        if hour not in window:
            return None
    elif period == "中午":
        if hour in (1, 2):
            hour += 12
        if hour not in range(11, 15):
            return None
    elif period in ("早上", "上午", "凌晨"):
        window = range(7) if period == "凌晨" else range(5, 12)
        if hour not in window:
            return None
    elif numeric is None and 1 <= hour <= 12:
        return None  # “九点” alone does not distinguish 09:00 and 21:00.
    return f"{hour:02}:{minute:02}"


def _fields(action, match):
    """Expand the public expression to the fields it explicitly mentions."""
    if action == "clock":
        if match[1] in ("今晚", "明晚"):
            yield "visitDay", "today" if match[1] == "今晚" else "tomorrow"
        yield "visitTime", _clock(match)
    elif action in ("locks", "unlock"):
        for key in ("lockPrice", "lockRadius"):
            yield (key, True) if action == "locks" else ("clear", key)
    elif action == "clear:visitTime":
        yield "clear", "visitTime"
        yield "clear", "visitDay"
    elif action == "facility":
        yield "facility", "socket" if match[2] == "插座" else "wifi"
        if _STRENGTH.get(match[1]) == "required":
            yield "facilityRequired", True
    elif ":" in action:
        field, value = action.split(":", 1)
        yield field, {"true": True, "false": False}.get(value, value)
    elif action == "keyword":
        yield "category", KEYWORDS[match[0]]
        yield "keyword", match[0]
    elif action in ("category", "area"):
        yield action, match[0]
    elif action in ("feature", "prefer"):
        feature, strength = match.groups() if action == "feature" else match.groups()[::-1]
        key = "privateRoom" if feature == "包厢" else "quiet"
        yield "preferences." + key, _STRENGTH.get(strength, "prefer")
    elif action == "radiusMeters":
        yield action, int(Decimal(match[1]) * (1 if match[2] == "米" else 1000))
        if _LOCKED.search(match[0]):
            yield "lockRadius", True
    elif action == "nearby":
        yield "radiusMeters", 5000
    elif action == "minScore":
        yield action, int(Decimal(match[1]) * 10)
    elif action == "maxPrice":
        yield action, int(match[1])
        if _LOCKED.search(match[0]):
            yield "lockPrice", True
    elif action == "limit":
        yield action, _NUMBERS[match[1]] if match[1] in _NUMBERS else int(match[1])
    else:
        raise ValueError("unhandled term")


def extract(question: str) -> dict:
    """Produce an independent constraint check. No hidden defaults, previous turns or identity."""
    tokens = scan(question)
    result = {}
    clear = []
    ambiguous = {"intent": "clarify", "reason": "unsupported"}
    explicit_radius = any(action == "radiusMeters" for action, _ in tokens)
    scene = any(action.startswith("scene:") for action, _ in tokens)
    # A group budget has no safe headcount or per-person conversion.
    if any(action == "amount" or (scene and action == "maxPrice" and "人均" not in term[0])
           for action, term in tokens):
        return {"intent": "clarify", "reason": "budget_scope"}
    facilities = {(term[2] == "插座", _STRENGTH.get(term[1]) == "required")
                  for action, term in tokens if action == "facility"}
    if len({required for _, required in facilities}) > 1:
        return ambiguous  # Do not extend an explicit requirement to a different facility.
    for action, match in tokens:
        if action == "nearby" and explicit_radius:
            continue
        for key, value in _fields(action, match):
            if key == "facility" and len(facilities) == 2:
                value = "both"
            if key in ("visitDay", "visitTime") and (value is None or result.get(key, value) != value):
                return {"intent": "clarify", "reason": "time_scope"}
            if key == "clear":
                if value in result:
                    return ambiguous
                if value not in clear:
                    clear.append(value)
                continue
            if key == "radiusMeters" and not 1 <= value <= 5000:
                return {"intent": "clarify", "reason": "radius_limit"}
            if ((key == "minScore" and value > 50) or (key == "limit" and not 1 <= value <= 20)
                    or key in clear or key in result and result[key] != value):
                return ambiguous
            result[key] = value

    if ("visitTime" in result and result["visitTime"] < "17:00"
            and any(action.startswith("visitDay:") and token[0] in _EVENING for action, token in tokens)):
        return {"intent": "clarify", "reason": "time_scope"}
    if (("maxPrice" in clear and result.get("lockPrice"))
            or ("radiusMeters" in clear and result.get("lockRadius"))):
        return ambiguous
    if "facility" in result and any(key.startswith("facility.") for key in clear):
        return ambiguous
    changes = {"intent": "find_shops", "set": {}, "clear": clear}
    for key, value in result.items():
        if key == "limit":
            changes[key] = value
        elif key.startswith("preferences."):
            changes["set"].setdefault("preferences", []).append(
                {"feature": key.split(".")[1], "strength": value})
        else:
            changes["set"][key] = value
    return changes
