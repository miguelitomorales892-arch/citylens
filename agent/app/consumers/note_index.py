"""Single-worker, opt-in synchronization of Java-approved excerpts."""
import asyncio
from contextlib import closing
import hashlib
import os
from pathlib import Path
import sqlite3
import threading
import time
from typing import Literal

from fastapi.responses import JSONResponse
from pydantic import Field, model_validator

from app.consumers import vectors
from app.core.http import error
from app.rag.snapshot import Query, Segment, TEXT, UNSAFE
from app.schemas.protocol import EntityId, StrictModel, validate_reply

SCOPE = ("delta14", "i14")
WRITER = threading.Lock()
READERS = threading.BoundedSemaphore(2)
SEARCH = threading.Lock()


class Note(StrictModel):
    noteId: EntityId
    shopId: EntityId
    version: EntityId
    operation: Literal["upsert", "delete"]
    approved: bool
    fragments: list[str] = Field(max_length=8)

    @model_validator(mode="after")
    def validate_delivery(self):
        if self.approved != (self.operation == "upsert") or bool(self.fragments) != self.approved:
            raise ValueError("inconsistent approval")
        if not all(TEXT.fullmatch(t) and t.strip() and not UNSAFE.search(t) for t in self.fragments):
            raise ValueError("invalid excerpt")
        return self

    def digest(self):
        return hashlib.sha256(self.model_dump_json().encode()).hexdigest()

    def parts(self):
        return [Segment(shopId=self.shopId, noteId=self.noteId, version=self.version, segment=i, text=t)
                for i, t in enumerate(self.fragments)]


class Delivery(StrictModel):
    requestId: str = Field(pattern=r"^[0-9a-f]{32}$")
    indexVersion: Literal["i14"]
    expiresAtMs: int = Field(ge=1, le=2**63 - 1)
    notes: list[Note] = Field(min_length=1, max_length=10)

    @model_validator(mode="after")
    def check_batch(self):
        if len({n.noteId for n in self.notes}) != len(self.notes):
            raise ValueError("duplicate note")
        if sum(len(n.fragments) for n in self.notes) > 20:
            raise ValueError("fragment budget")
        if sum(len(t) for n in self.notes for t in n.fragments) > 4000:
            raise ValueError("text budget")
        return self


class Conflict(Exception):
    pass


class Busy(Exception):
    pass


def _database():
    path = Path(os.getenv("CITYLENS_NOTE_DB", "/var/lib/citylens-notes/index.db"))
    if not path.is_absolute():
        raise ValueError("invalid index path")
    return path


def _check(end):
    if time.monotonic() >= end:
        raise TimeoutError


def _reserve(db, notes):
    # Persist the highest accepted revision *before* touching Milvus. A crash
    # cannot serve the old text, roll a tombstone back or activate partial rows.
    db.execute("PRAGMA secure_delete = ON")
    db.execute("""CREATE TABLE IF NOT EXISTS notes_i14 (
                  id TEXT PRIMARY KEY, shop TEXT NOT NULL, revision INTEGER NOT NULL,
                  digest TEXT NOT NULL, payload TEXT)""")
    db.execute("CREATE INDEX IF NOT EXISTS by_shop_i14 ON notes_i14(shop)")
    with db:
        db.execute("BEGIN IMMEDIATE")
        for note in notes:
            old = db.execute("SELECT revision, digest FROM notes_i14 WHERE id=?", (note.noteId,)).fetchone()
            revision, digest = int(note.version), note.digest()
            if old and (old[0] > revision or (old[0] == revision and old[1] != digest)):
                raise Conflict
            if not old or old[0] < revision:
                db.execute("INSERT OR REPLACE INTO notes_i14 VALUES(?,?,?,?,NULL)",
                           (note.noteId, note.shopId, revision, digest))


def prepare_index():
    """Make an empty author index readable before the first permission grant."""
    with closing(sqlite3.connect(_database(), timeout=1)) as db:
        _reserve(db, [])


def _synchronize(delivery, end):
    _check(end)
    with closing(sqlite3.connect(_database(), timeout=.1)) as db:
        _reserve(db, delivery.notes)
        _check(end)
        vectors.reconcile(delivery.notes, end)
        _check(end)
        # One local commit publishes the verified set. A delete has no stored
        # text, but its revision and digest remain for replay protection.
        with db:
            for note in delivery.notes:
                key = (note.noteId, int(note.version), note.digest())
                payload = note.model_dump_json() if note.approved else None
                updated = db.execute("""UPDATE notes_i14 SET payload=?, shop=?
                                        WHERE id=? AND revision=? AND digest=?""",
                                     (payload, note.shopId, *key))
                row = db.execute("SELECT shop, payload FROM notes_i14 WHERE id=? AND revision=? AND digest=?",
                                 key).fetchone()
                if updated.rowcount != 1 or row != (note.shopId, payload):
                    raise Conflict
            _check(end)
    _check(end)
    return dict(requestId=delivery.requestId, indexVersion=delivery.indexVersion,
                verified=[dict(noteId=n.noteId, version=n.version) for n in delivery.notes])


def _load(shop_ids, end):
    _check(end)
    sql = """SELECT id, shop, revision, digest, payload FROM notes_i14
             WHERE payload IS NOT NULL AND shop IN ({}) ORDER BY id LIMIT 513"""
    shops = {s: {} for s in shop_ids}
    count = 0
    with closing(sqlite3.connect(_database().as_uri() + "?mode=ro", uri=True, timeout=.05)) as db:
        for key, shop, revision, digest, payload in db.execute(sql.format(",".join("?" for _ in shop_ids)), shop_ids):
            _check(end)
            note = Note.model_validate_json(payload)
            if (not note.approved or note.digest() != digest or note.noteId != key
                    or note.shopId != shop or int(note.version) != revision):
                raise ValueError("inconsistent local index")
            count += len(note.fragments)
            if count > 512:
                raise ValueError("local corpus limit")
            for part in note.parts():
                shops[shop][part.key] = (part, digest)
    return shops


async def _bounded(gate, action, end, *args):
    # The slot belongs to the real synchronous worker, even when the HTTP
    # waiter times out. No delivery waits behind another delivery.
    def run():
        if not gate.acquire(blocking=False):
            raise Busy
        try:
            _check(end)
            return action(*args, end)
        finally:
            gate.release()

    async with asyncio.timeout(end - time.monotonic()):
        return await asyncio.to_thread(run)


async def index_notes(delivery):
    if os.getenv("CITYLENS_NOTE_SYNC") != "true":
        return error(503, "not_configured")
    left = delivery.expiresAtMs / 1000 - time.time()
    if not .1 < left <= 30:
        return error(400, "invalid_request")
    try:
        return await _bounded(WRITER, _synchronize, time.monotonic() + left - .05, delivery)
    except Conflict:
        return error(409, "revision_conflict")
    except Busy:
        return error(429, "busy")
    except Exception:
        return error(503, "unavailable")


async def retrieve(request, started):
    if os.getenv("CITYLENS_NOTE_DELTA") != "true":
        return error(503, "not_configured")
    from app.graph.notes import fuse

    end = started + min(request.remainingMs / 1000, 3.2) - .025
    try:
        query = Query.parse(request.query)
        shops = await _bounded(READERS, _load, end, request.shopIds)
        ranked = {}
        if any(shops.values()):
            try:
                # Reserve time for same-source keyword fallback and assembly.
                budget = min(1.0, (end - time.monotonic()) * .75)
                ranked = await _bounded(SEARCH, vectors.search, time.monotonic() + budget, shops, query)
            except Exception:
                ranked = None
            # A revoke or move may have committed during a slow vector call.
            # Never degrade onto a pre-revocation copy of the keyword rows.
            current = await _bounded(READERS, _load, end, request.shopIds)
            if current != shops:
                shops, ranked = current, None
        rows = []
        for shop, parts in shops.items():
            keywords = query.keywords(p for p, _ in parts.values())
            candidates = fuse(keywords, (ranked or {}).get(shop, []), limit=request.perShopLimit)
            rows.append(dict(shopId=shop, status="matched" if candidates else "empty", candidates=candidates))
        _check(end)
        result = validate_reply(request, dict(requestId=request.requestId, snapshotVersion=SCOPE[0],
                                              indexVersion=SCOPE[1], shops=rows))
        return JSONResponse(result.model_dump(), headers={
            "X-CityLens-Retrieval": "keyword" if ranked is None else "hybrid",
            "X-CityLens-Degraded": str(ranked is None).lower(),
        })
    except PermissionError:
        return error(400, "invalid_request")
    except Exception:
        return error(503, "unavailable")
