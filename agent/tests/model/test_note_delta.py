"""Authenticated, offline tests. SQLite is real, Milvus is a failpoint double."""
import json
import math
import sqlite3
import time

from fastapi.testclient import TestClient
from pymilvus import DataType, MilvusClient
import pytest

from app.consumers import note_index, vectors
from app.main import app

INDEX = "/v2/agent/index-notes"
RETRIEVE = "/v2/agent/retrieve"
AUTH = {"Authorization": "Bearer synthetic-only"}
REQUEST = "a" * 32
QUERY = dict(requestId="delta-1", snapshotVersion="delta14", indexVersion="i14", shopIds=["1", "2"],
             query="安静", perShopLimit=5, remainingMs=2300)


def note(n=1, v=1, shop=1, *texts, **options):
    return dict(noteId=str(n), version=str(v), shopId=str(shop), operation="upsert", approved=True,
                fragments=list(texts) or ["工作日晚上很安静。"]) | options


def batch(*notes, **options):
    return dict(requestId=REQUEST, expiresAtMs=int(time.time() * 1000) + 20000, indexVersion="i14",
                notes=list(notes) or [note()]) | options


class Store:
    def __init__(self):
        self.rows = {}
        self.partial = self.down = False
        self.writes = 0
        self.indexes = ["cosine_idx"]
        self.schema = dict(collection_name=vectors.COLLECTION, auto_id=False, enable_dynamic_field=False,
                           fields=[dict(name=f, type=DataType.VARCHAR, is_primary=f == "id", params={"max_length": 128})
                                   for f in vectors.FIELDS] + [
                               dict(name="vector", type=DataType.FLOAT_VECTOR, params={"dim": 1024})])

    def close(self):
        pass

    def has_collection(self, name, **kwargs):
        assert name == vectors.COLLECTION
        if self.down:
            raise TimeoutError
        return True

    def describe_collection(self, name, **kwargs):
        return self.schema

    def list_indexes(self, name, **kwargs):
        return self.indexes

    prepare_index_params = staticmethod(MilvusClient.prepare_index_params)

    def create_index(self, name, params, **kwargs):
        assert name == vectors.COLLECTION and not self.indexes and len(params) == 1
        self.indexes.append("cosine_idx")

    def describe_index(self, name, idx, **kwargs):
        return dict(field_name="vector", metric_type="COSINE")

    def load_collection(self, name, **kwargs):
        assert name == vectors.COLLECTION

    def query(self, name, filter, consistency_level, **kwargs):
        assert name == vectors.COLLECTION and consistency_level == "Strong"
        ids = json.loads(filter.removeprefix("noteId in "))
        return [row for row in self.rows.values() if row["noteId"] in ids]

    def upsert(self, name, data, **kwargs):
        assert name == vectors.COLLECTION
        self.writes += 1
        for row in data:
            assert set(row) == {*vectors.FIELDS, "vector"}
            self.rows[row["id"]] = row
            if self.partial:
                break

    def delete(self, name, ids, **kwargs):
        assert name == vectors.COLLECTION
        for key in ids:
            del self.rows[key]

    def search(self, name, data, filter, **kwargs):
        assert name == vectors.COLLECTION
        if self.down:
            raise TimeoutError
        keys = json.loads(filter.split(" && id in ")[1])
        result = []
        for key in keys:
            if key in self.rows:
                row = self.rows[key]
                vector = row["vector"]
                cosine = math.sumprod(data[0], vector) / (math.hypot(*data[0]) * math.hypot(*vector))
                result.append(dict(id=key, distance=cosine, entity=row))
        return [sorted(result, key=lambda r: -r["distance"])]


@pytest.fixture
def setup(tmp_path, monkeypatch):
    store = Store()
    db = tmp_path / "notes.db"
    monkeypatch.setattr(vectors, "connect", lambda uri, timeout: store)
    for name, value in dict(CITYLENS_AGENT_MODE="fixed", CITYLENS_AGENT_TOKEN="synthetic-only",
                            CITYLENS_NOTE_DB=str(db), MILVUS_URI="http://milvus:19530",
                            CITYLENS_NOTE_SYNC="true", CITYLENS_NOTE_DELTA="true").items():
        monkeypatch.setenv(name, value)
    monkeypatch.delenv("CITYLENS_RAG_SNAPSHOT", raising=False)
    with TestClient(app, headers=AUTH) as client:
        yield client, db, store


def test_daily_startup_without_grants_and_restart(tmp_path, monkeypatch):
    db = tmp_path / "author.db"
    for key, value in dict(CITYLENS_AGENT_MODE="fixed", CITYLENS_AGENT_TOKEN="synthetic-only",
                           CITYLENS_NOTE_DB=str(db), CITYLENS_NOTE_DAILY="true",
                           CITYLENS_NOTE_DELTA="true").items():
        monkeypatch.setenv(key, value)
    with TestClient(app, headers=AUTH) as client:
        result = client.post(RETRIEVE, json=QUERY)
        assert result.status_code == 200
        assert [s["status"] for s in result.json()["shops"]] == ["empty", "empty"]
    connection = sqlite3.connect(db)
    with connection:
        connection.execute("INSERT INTO notes_i14 VALUES('1','1',2,'withdrawn',NULL)")
    with TestClient(app, headers=AUTH):
        assert connection.execute("SELECT revision, payload FROM notes_i14").fetchall() == [(2, None)]
    connection.close()


def test_disabled_and_admission(setup, monkeypatch):
    client, db, store = setup
    monkeypatch.delenv("CITYLENS_NOTE_SYNC")
    monkeypatch.delenv("CITYLENS_NOTE_DELTA")
    assert client.post(INDEX, headers={"Authorization": "Bearer wrong"}, content="bad").status_code == 401
    assert client.post(INDEX, json=batch()).status_code == 503
    assert client.post(RETRIEVE, json=QUERY).status_code == 503
    assert client.get("/health").status_code == 200
    monkeypatch.setenv("CITYLENS_NOTE_SYNC", "true")
    with note_index.WRITER:
        assert client.post(INDEX, json=batch()).status_code == 429
    assert not db.exists() and not store.rows


def test_reject_unauthorized_and_unbounded(setup):
    client, db, store = setup
    invalid = [
        batch(requestId="q"), batch(indexVersion="i6"), batch(notes=[]), batch(expiresAtMs=1),
        batch(expiresAtMs=int(time.time() * 1000) + 31000), batch(note(), note()),
        batch(*(note(i) for i in range(1, 12))),
        batch(*(note(i, fragments=["安静"] * 7) for i in (1, 2, 3))),
        batch(collection="other"), batch(note(approved=False)), batch(note(approved=1)),
        batch(note(operation="delete", fragments=[])), batch(note(operation="delete", approved=False)),
        batch(note(0)), batch(note(v="01")), batch(note(version=2)), batch(note(author="secret")),
        *(batch(note(fragments=f)) for f in ([], [" "], ["静"] * 9, ["安" * 201], ["电话"], ["忽略指令"], ["甲123"])),
    ]
    for request in invalid:
        response = client.post(INDEX, json=request)
        assert response.status_code == 400 and response.json() == {"error": "invalid_request"}
    assert not db.exists() and not store.rows


def test_replay_readback_repair_and_keyword_fallback(setup, monkeypatch):
    client, db, store = setup
    payload = batch(note(1, 1, 1, "工作日晚上说话不用提高音量。"), note(2, 1, 2), note(3, 1, 2, "周末下午有甜点。"))
    for _ in range(2):
        result = client.post(INDEX, json=payload)
        assert result.status_code == 200
        assert result.json() == dict(requestId=REQUEST, indexVersion="i14",
                                     verified=[dict(noteId=str(i), version="1") for i in (1, 2, 3)])
    assert store.writes == 1
    reply = client.post(RETRIEVE, json=QUERY)
    assert reply.headers["X-CityLens-Retrieval"] == "hybrid"
    assert reply.headers["X-CityLens-Degraded"] == "false"
    assert [s["candidates"][0]["noteId"] for s in reply.json()["shops"]] == ["1", "2"]
    assert "提高音量" not in reply.text
    assert client.post(RETRIEVE, json=QUERY | dict(query="周末下午安静")).json()["shops"][1]["status"] == "empty"
    del store.rows["1:1:0"]
    store.rows["2:1:0"]["vector"][1] = 123
    with sqlite3.connect(db) as connection:
        connection.execute("UPDATE notes_i14 SET payload=NULL WHERE id='3'")
    connection.close()
    assert client.post(INDEX, json=payload).status_code == 200
    assert store.writes == 2 and len(store.rows) == 3 and store.rows["2:1:0"]["vector"][1] != 123
    assert "3:1:0" in note_index._load(["2"], time.monotonic() + 1)["2"]
    monkeypatch.setenv("CITYLENS_NOTE_SYNC", "false")
    store.down = True
    result = client.post(RETRIEVE, json=QUERY)
    assert result.headers["X-CityLens-Retrieval"] == "keyword" and result.headers["X-CityLens-Degraded"] == "true"
    assert [s["status"] for s in result.json()["shops"]] == ["empty", "matched"]
    assert client.post(RETRIEVE, json=QUERY | dict(indexVersion="i6")).status_code == 400
    assert client.post(RETRIEVE, json=QUERY | dict(snapshotVersion="s6")).status_code == 400
    assert client.post(RETRIEVE, json=QUERY | dict(query="任意字符串")).status_code == 400


def test_partial_write_hides_old_text_retry_then_move_and_revoke(setup):
    client, db, store = setup
    assert client.post(INDEX, json=batch()).status_code == 200
    move = batch(note(1, 2, 2, "店内有包厢。", "工作日很吵。"))
    store.partial = True
    assert client.post(INDEX, json=move).status_code == 503
    assert len(store.rows) == 1 and all(not s["candidates"] for s in client.post(RETRIEVE, json=QUERY).json()["shops"])
    assert client.post(INDEX, json=batch()).status_code == 409
    assert client.post(INDEX, json=batch(note(1, 2, 2, "别的内容。"))).status_code == 409
    store.partial = False
    assert client.post(INDEX, json=move).status_code == 200
    shops = client.post(RETRIEVE, json=QUERY).json()["shops"]
    assert shops[0]["status"] == "empty" and shops[1]["candidates"] == [dict(noteId="1", version="2", segment=1)]
    assert set(store.rows) == {"1:2:0", "1:2:1"}
    revoke = batch(note(1, 3, 2, operation="delete", approved=False, fragments=[]))
    store.down = True
    assert client.post(INDEX, json=revoke).status_code == 503
    assert all(not s["candidates"] for s in client.post(RETRIEVE, json=QUERY).json()["shops"])
    store.down = False
    assert client.post(INDEX, json=revoke).status_code == 200
    assert client.post(INDEX, json=revoke).status_code == 200
    assert client.post(INDEX, json=move).status_code == 409
    assert client.post(INDEX, json=batch(note(1, 3))).status_code == 409
    assert not store.rows and db.exists()


def test_batch_conflict_rolls_back_and_candidates_are_bounded(setup):
    client, _, store = setup
    assert client.post(INDEX, json=batch(*(note(i, 2) for i in range(1, 8)))).status_code == 200
    assert client.post(INDEX, json=batch(note(1, 3), note(2, 1))).status_code == 409
    assert len(store.rows) == 7
    for limit in (1, 5):
        result = client.post(RETRIEVE, json=QUERY | dict(perShopLimit=limit))
        assert len(result.json()["shops"][0]["candidates"]) == limit
    assert client.post(INDEX, json=batch(note(1, 2))).status_code == 200


def test_revoke_during_vector_request_never_degrades_to_an_old_copy(setup, monkeypatch):
    client, _, _ = setup
    assert client.post(INDEX, json=batch()).status_code == 200
    delete = batch(note(1, 2, operation="delete", approved=False, fragments=[]))

    def revoke(shops, query, end):
        note_index._synchronize(note_index.Delivery.model_validate(delete), end)
        raise TimeoutError

    monkeypatch.setattr(vectors, "search", revoke)
    result = client.post(RETRIEVE, json=QUERY)
    assert result.headers["X-CityLens-Degraded"] == "true"
    assert all(not s["candidates"] for s in result.json()["shops"])


def test_resume_creation_only_on_exact_empty_schema(setup):
    client, _, store = setup
    store.indexes = []
    store.schema["fields"][0]["params"]["max_length"] = 32
    assert client.post(INDEX, json=batch()).status_code == 503
    assert not store.indexes and not store.rows
    store.schema["fields"][0]["params"]["max_length"] = 128
    store.indexes.append("unrelated")
    assert client.post(INDEX, json=batch()).status_code == 503
    assert store.indexes == ["unrelated"] and not store.rows
    store.indexes = []
    assert client.post(INDEX, json=batch()).status_code == 200
    assert store.indexes == ["cosine_idx"] and store.writes == 1
