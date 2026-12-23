"""Bounded Qwen requests and deterministic local features for the bundled notes."""
from dataclasses import dataclass
import hashlib
import math
import os
import re
import time

import httpx

from app.rag.snapshot import TERMS

DIMENSION = 1024
MODELS = {"bailian": "qwen3.7-text-embedding-flash", "local": "features-v1", "test": "test-v1"}
BATCH = 20


class Unavailable(Exception):
    """Only safe reason codes cross the retrieval boundary."""


@dataclass
class Meter:
    calls: int = 0
    tokens: int = 0
    embedding_runs: int = 0
    embedding_joined: int = 0
    cache_hits: int = 0
    milvus_runs: int = 0
    deadline: float | None = None

    def take(self, other):
        for field in ("calls", "tokens", "embedding_runs", "embedding_joined", "cache_hits", "milvus_runs"):
            setattr(self, field, getattr(self, field) + getattr(other, field))
            setattr(other, field, 0)


def validate_vector(values):
    if (not isinstance(values, (tuple, list)) or len(values) != DIMENSION
            or any(type(v) not in (int, float) or not math.isfinite(v) or abs(v) > 1e10 for v in values)
            or not any(values)):
        raise ValueError("invalid embedding")
    return [float(v) for v in values]


def offline(text):
    """Lexical features for offline retrieval, not a semantic embedding model."""
    values = [0.0] * DIMENSION
    for i, terms in enumerate(TERMS.values()):
        if any(term in text for term in terms):
            values[i] = 4.0
    for i, term in enumerate(("工作日", "周末", "下午", "晚餐", "午餐"), 8):
        if term in text.replace("晚上", "晚餐"):
            values[i] = 1.0
    for i in range(len(text)):
        n = hashlib.sha256(text[i:i + 2].encode()).digest()
        values[16 + int.from_bytes(n[:2]) % (DIMENSION - 16)] += 0.1
    return values


def credential():
    path = os.getenv("DASHSCOPE_API_KEY_FILE")
    if not path:
        return ""
    try:
        with open(path, "rb") as file:
            key = file.read(515).decode("ascii").removesuffix("\n").removesuffix("\r")
    except (OSError, UnicodeError):
        return ""
    return key if re.fullmatch("[!-~]{1,512}", key) else ""


def configured_provider():
    provider = os.getenv("CITYLENS_RAG_PROVIDER", "bailian")
    if provider == "auto":
        return "bailian" if credential() else "local"
    return provider


def endpoint():
    workspace = os.getenv("DASHSCOPE_WORKSPACE_ID", "")
    if workspace and not re.fullmatch(r"[a-zA-Z0-9-]{1,63}", workspace):
        raise Unavailable("configuration")
    host = f"{workspace}.cn-beijing.maas.aliyuncs.com" if workspace else "dashscope.aliyuncs.com"
    return f"https://{host}/compatible-mode/v1/embeddings"


class Embeddings:
    def __init__(self, provider, snapshot):
        self.provider = provider
        self.model = MODELS[provider]
        self.snapshot = snapshot

    async def encode(self, texts, meter, *, documents=False):
        from app.rag.snapshot import Query

        if not 1 <= len(texts) <= BATCH:
            raise ValueError("invalid embedding batch")
        for text in texts:
            if documents:
                if text not in self.snapshot.texts:
                    raise PermissionError
            else:
                Query.parse(text)
        if self.provider in ("test", "local"):
            return [offline(text) for text in texts]
        key = credential()
        if not key:
            raise Unavailable("missing_key")
        url = endpoint()
        body = {"model": self.model, "input": texts, "dimensions": DIMENSION, "encoding_format": "float"}
        try:
            timeout = min(4.0, meter.deadline - time.monotonic()) if meter.deadline else 4.0
            if timeout <= 0:
                raise Unavailable("deadline")
            async with httpx.AsyncClient(timeout=timeout, trust_env=False, follow_redirects=False) as client:
                meter.calls += 1
                async with client.stream("POST", url, json=body, headers={"Authorization": "Bearer " + key}) as resp:
                    if resp.status_code != 200:
                        raise Unavailable("embedding_http")
                    data = bytearray()
                    async for chunk in resp.aiter_bytes():
                        if len(data) + len(chunk) > 1024 * 1024:
                            raise Unavailable("embedding_response")
                        data.extend(chunk)
            import json
            payload = json.loads(data)
            tokens = payload["usage"]["total_tokens"]
            if type(tokens) is not int or not 0 < tokens <= len(texts) * 4096:
                raise ValueError
            meter.tokens += tokens
            rows = payload["data"]
            if (payload.get("model") != self.model or not isinstance(rows, list) or len(rows) != len(texts)
                    or any(type(row["index"]) is not int for row in rows)
                    or sorted(row["index"] for row in rows) != list(range(len(texts)))):
                raise ValueError
            return [validate_vector(row["embedding"]) for row in sorted(rows, key=lambda r: r["index"])]
        except (httpx.HTTPError, ValueError, KeyError, TypeError, OverflowError, RecursionError):
            raise Unavailable("embedding_response") from None
