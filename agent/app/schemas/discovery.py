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
_STRENGTH = {"最重要": "priority", "优先": "priority", "必须": "required", "一定要": "required",
             "要求": "required", "必须有": "required"}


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


def _fields(action, match):
    """Expand the public expression to the fields it explicitly mentions."""
    if ":" in action:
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
    elif action == "nearby":
        yield "radiusMeters", 5000
    elif action == "minScore":
        yield action, int(Decimal(match[1]) * 10)
    elif action == "maxPrice":
        yield action, int(match[1])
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
    for action, match in tokens:
        if action == "nearby" and explicit_radius:
            continue
        for key, value in _fields(action, match):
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
