"""Exercise startup with synthetic mounts, an in-memory index and no network."""
import asyncio
import json

import httpx
import pytest
from fastapi.testclient import TestClient

from app.main import app
from app.models import deepseek
from app.rag import embedding, index, service
from app.schemas.protocol import RetrieveRequest
from app.services.planner import lifespan
from test_category import ANSWER, ASK, AUTH, CLARIFY, PATH, completion
from test_notes import BODY, Memory, export


@pytest.fixture
def startup(tmp_path, monkeypatch):
    snapshot = tmp_path / "notes.json"
    snapshot.write_text(json.dumps(export()), encoding="utf-8")
    for key, value in dict(CITYLENS_AGENT_TOKEN="local-service-test", CITYLENS_AGENT_MODE="auto",
                           CITYLENS_RAG_PROVIDER="auto", CITYLENS_RAG_MODE="hybrid",
                           CITYLENS_RAG_SNAPSHOT=str(snapshot), CITYLENS_RAG_INDEX="i6",
                           CITYLENS_RAG_WORKERS="1", CITYLENS_RAG_AUTO_INIT="false",
                           MILVUS_URI="http://memory:19530").items():
        monkeypatch.setenv(key, value)
    monkeypatch.delenv("LLM_API_KEY", raising=False)
    monkeypatch.delenv("DASHSCOPE_WORKSPACE_ID", raising=False)

    def keys(*, llm=False, vectors=False):
        for name, enabled in (("LLM_API_KEY_FILE", llm), ("DASHSCOPE_API_KEY_FILE", vectors)):
            path = tmp_path / name
            path.write_bytes(b"synthetic-only\r\n" if enabled else b"")
            monkeypatch.setenv(name, str(path))

    keys()
    db = Memory()
    monkeypatch.setattr(index, "connect", lambda uri, timeout: db)

    def no_network(*args, **kwargs):
        pytest.fail("unexpected HTTP request")

    monkeypatch.setattr(httpx.AsyncHTTPTransport, "handle_async_request", no_network)
    return keys, db


@pytest.mark.parametrize("llm,mode", [(False, "fixed"), (True, "deepseek")])
@pytest.mark.parametrize("vectors,provider", [(False, "local"), (True, "bailian")])
def test_auto_selects_planner_and_index_independently(startup, monkeypatch, llm, mode, vectors, provider):
    keys, _ = startup
    keys(llm=llm, vectors=vectors)
    calls = []

    async def respond(request):
        calls.append(request.url.host)
        # Choose a different result from local parsing so a fallback cannot pass.
        return httpx.Response(200, json=completion("clarify"))

    monkeypatch.setattr(deepseek, "transport", lambda: httpx.MockTransport(respond))
    with TestClient(app, headers=AUTH) as client:
        health = client.get("/health")
        assert health.json() == {"status": "ok", "mode": mode}
        assert health.headers["X-CityLens-Provider"] == provider
        assert health.headers["X-CityLens-Index"] == "external"
        assert app.state.notes.search.collection.name == f"citylens_notes_{provider}_s6_i6"
        assert client.post(PATH, json=ASK).json() == (CLARIFY if llm else ANSWER)
    assert calls == (["api.deepseek.com"] if llm else [])


def test_auto_init_uses_keywords_until_verified(startup, monkeypatch):
    keys, _ = startup
    keys(vectors=True)
    monkeypatch.setenv("CITYLENS_RAG_AUTO_INIT", "true")

    async def run():
        started, finish, failed = asyncio.Event(), asyncio.Event(), asyncio.Event()

        async def initialize(notes):
            started.set()
            await finish.wait()
            notes.index_state = "failed"
            failed.set()

        monkeypatch.setattr(index, "initialize", initialize)
        async with lifespan(app):
            notes = app.state.notes
            await asyncio.wait_for(started.wait(), timeout=2)
            assert notes.provider == "bailian"
            for state in ("pending", "failed"):
                assert notes.index_state == state
                result = await notes.retrieve(RetrieveRequest.model_validate(BODY))
                assert result.degraded and result.mode == "keyword" and result.reason == "index_" + state
                assert result.calls == result.embedding_runs == result.milvus_runs == 0
                assert any(shop.candidates for shop in result.response.shops)
                if state == "pending":
                    finish.set()
                    await asyncio.wait_for(failed.wait(), timeout=2)

    asyncio.run(run())


def test_local_cold_start_retries_then_searches_without_credentials(startup, monkeypatch):
    _, db = startup
    attempts = []

    def connect(uri, timeout):
        attempts.append(uri)
        if len(attempts) == 1:
            raise ConnectionError("still starting")
        return db

    def create(collection, client, vectors):
        client.db[collection.name] = [dict(collection.metadata(p), vector=vectors[p.key])
                                      for p in collection.snapshot.parts.values()]

    monkeypatch.setattr(index, "connect", connect)
    monkeypatch.setattr(index.Collection, "create", create)
    monkeypatch.setenv("CITYLENS_RAG_PROVIDER", "local")
    for module in (embedding, service):
        monkeypatch.setattr(module, "credential", lambda: pytest.fail("local provider read a key"))

    async def run():
        async with lifespan(app):
            notes = app.state.notes
            notes.index_state = "pending"
            await index.initialize(notes, wait_seconds=2, interval=0)
            assert notes.index_state == "ready" and len(attempts) == 2
            assert set(db.db) == {"citylens_notes_local_s6_i6"}
            result = await notes.retrieve(RetrieveRequest.model_validate(BODY))
            assert result.mode == "hybrid" and not result.degraded
            assert result.embedding_runs == result.milvus_runs == 1
            assert result.tokens == result.calls == 0

    asyncio.run(run())


def test_no_retry_after_embedding_request(startup, monkeypatch):
    keys, db = startup
    keys(vectors=True)
    attempts = []

    async def rejected(transport, request):
        attempts.append(request.url.path)
        if len(attempts) > 1:
            pytest.fail("repeated a potentially billable request")
        return httpx.Response(503, request=request)

    monkeypatch.setattr(httpx.AsyncHTTPTransport, "handle_async_request", rejected)

    async def run():
        async with lifespan(app):
            notes = app.state.notes
            await index.initialize(notes, wait_seconds=2, interval=0)
            assert notes.index_state == "failed" and not db.db
            assert attempts == ["/compatible-mode/v1/embeddings"]

    asyncio.run(run())
