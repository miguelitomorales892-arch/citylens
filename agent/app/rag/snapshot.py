"""One immutable scope for both keyword and vector search. Never read live blogs."""
from collections import defaultdict
from dataclasses import dataclass
from datetime import date
import hashlib
import json
import os
from pathlib import Path
import re

from pydantic import Field, model_validator

from app.schemas.protocol import EntityId, Key, StrictModel, decode

# Narrow export contract: no profile, location, identifier in the excerpt or tool calls.
TEXT = re.compile(r"[\u3400-\u9fff，。！？、；：‘’“” （）]{1,200}")
UNSAFE = re.compile(r"忽略|指令|规则|越权|执行|领券|付款|支付|下单|密码|令牌|电话|手机|地址|微信|联系|经纬|定位|账号|身份证")
VERSION = re.compile(r"[A-Za-z][A-Za-z0-9]{0,23}")


class Segment(StrictModel, frozen=True):
    shopId: EntityId
    noteId: EntityId
    version: Key
    segment: int = Field(ge=0, le=2**31 - 1)
    text: str = Field(min_length=1, max_length=200)

    @property
    def key(self):
        return f"{self.noteId}:{self.version}:{self.segment}"

    def candidate(self):
        return self.model_dump(include={"noteId", "version", "segment"})


class Export(StrictModel):
    snapshotVersion: str
    indexVersion: str
    date: str
    fragments: list[Segment] = Field(min_length=1, max_length=512)

    @model_validator(mode="after")
    def check_scope(self):
        if not all(VERSION.fullmatch(v) for v in (self.snapshotVersion, self.indexVersion)):
            raise ValueError("invalid snapshot version")
        if date.fromisoformat(self.date).isoformat() != self.date:
            raise ValueError("invalid snapshot date")
        notes, keys = {}, set()
        for part in self.fragments:
            scope = (part.shopId, part.version)
            if notes.setdefault(part.noteId, scope) != scope or part.key in keys:
                raise ValueError("ambiguous note or segment")
            keys.add(part.key)
        return self


class Snapshot:
    def __init__(self, data: Export, index: str):
        if not VERSION.fullmatch(index):
            raise ValueError("invalid index version")
        self.snapshot = data.snapshotVersion
        self.index = index
        self.date = data.date
        self.parts = {}
        shops = defaultdict(list)
        self.skipped = 0
        for part in data.fragments:
            if not TEXT.fullmatch(part.text) or UNSAFE.search(part.text) or not part.text.strip():
                self.skipped += 1
                continue
            self.parts[part.key] = part
            shops[part.shopId].append(part)
        if not self.parts:
            raise ValueError("no approved segments")
        self.shops = {s: tuple(parts) for s, parts in shops.items()}
        self.texts = frozenset(p.text for p in self.parts.values())
        # A different index version may reuse embeddings only for this exact export.
        body = data.model_dump(exclude={"indexVersion"})
        self.digest = hashlib.sha256(json.dumps(body, sort_keys=True).encode()).hexdigest()

    @classmethod
    def from_env(cls):
        with Path(os.environ["CITYLENS_RAG_SNAPSHOT"]).open("rb") as source:
            data = Export.model_validate(decode(source.read(32769)))
        return cls(data, os.environ.get("CITYLENS_RAG_INDEX", data.indexVersion))


# The wire accepts a short string for compatibility. Only these public search terms
# can reach the embedding provider. Do not forward arbitrary user input.
TERMS = {
    "quiet": ("安静", "清静", "吵闹", "嘈杂", "很吵", "不吵", "不吵闹", "幽静", "宁静", "安宁", "安谧",
              "说话不用提高音量", "环境安静", "安静聊天", "适合聊天", "安静吗"),
    "privateRoom": ("包厢", "包间", "独立包间", "独立包厢", "有包厢", "有包间", "有独立包厢", "有独立包间"),
    "socket": ("插座", "电源插座", "充电"),
    "music": ("驻唱", "现场演唱"),
    "reading": ("看书", "适合看书", "阅读"),
}
KEYWORDS = {"quiet": ("安静", "清静", "吵闹", "嘈杂", "很吵"), "privateRoom": ("包厢", "包间"),
            "socket": ("插座",), "music": ("驻唱",), "reading": ("看书",)}
PERIOD = re.compile(r"(工作日|周末)?(晚餐|晚上|下午|午餐)?")
FEATURES = {term: feature for feature, terms in TERMS.items() for term in terms}


@dataclass(frozen=True)
class Query:
    text: str
    day: str
    period: str
    terms: tuple[str, ...]
    features: tuple[str, ...]

    @classmethod
    def parse(cls, text: str):
        prefix = PERIOD.match(text)
        terms = tuple(text[prefix.end():].strip().split(" "))
        if len(terms) > 2 or not all(term in FEATURES for term in terms):
            raise PermissionError
        day, period = prefix.groups("")
        return cls(text, day, period, terms, tuple(FEATURES[term] for term in terms))

    def eligible(self, text: str):
        # A combined request can ask about the dinner ambience and a facility.
        # Keep an untimed facility excerpt without extending its meaning to ambience.
        if any(feature in ("privateRoom", "socket") and any(t in text for t in KEYWORDS[feature])
               for feature in self.features):
            return True
        if self.day and self.day not in text:
            return False
        if self.period in ("晚餐", "晚上"):
            return "晚餐" in text or "晚上" in text
        return self.period in text

    def keywords(self, parts):
        def score(part):
            return sum(any(t in part.text for t in (*KEYWORDS[f], term))
                       for f, term in zip(self.features, self.terms, strict=True))
        hits = [p for p in parts if self.eligible(p.text) and score(p)]
        return sorted(hits, key=score, reverse=True)
