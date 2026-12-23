"""Private note operations. The public query is the only text eligible for model egress."""
import asyncio
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
import json
import os
import re
import time

from langsmith import tracing_context

from app.graph.notes import build_graph
from app.rag.capacity import Circuit, Flights, VectorCache, acquire
from app.rag.embedding import (DIMENSION, Embeddings, Meter, MODELS, Unavailable,
                               configured_provider, credential, validate_vector)
from app.rag.index import Collection, Search
from app.rag.snapshot import Query, Snapshot
from app.schemas.protocol import EvidenceRequest, EvidenceResponse, RetrieveRequest, RetrieveResponse, validate_reply

MODES = ("keyword", "vector", "hybrid")
MAX_RETRIEVAL_SECONDS = 3.2
NORMALIZATION = "public-phrase-v1"
# Java has already verified source identity, visibility and requested period.
# Recognise only complete, unambiguous sentences. Never interpret an embedded instruction.
PERIOD = r"(?:工作日|周末)?(?:晚餐|晚上|午餐|下午)?"
VERDICTS = {
    "quiet": (
        re.compile(PERIOD + r"(?:(?:环境)?(?:很|比较|非常)?(?:安静|清静)|说话不用提高音量)[。！]?"),
        re.compile(PERIOD + r"(?:环境)?(?:很|比较|非常)?(?:吵闹|嘈杂|吵)[。！]?"),
    ),
    "privateRoom": (
        re.compile(PERIOD + r"(?:店内)?有(?:独立包厢|包厢|独立包间)[。！]?"),
        re.compile(PERIOD + r"(?:店内)?没有(?:包厢|包间)[。！]?"),
    ),
}


def evidence(request: EvidenceRequest) -> EvidenceResponse:
    ids, labels = [], set()
    for fragment in request.fragments:
        for pattern, label in zip(VERDICTS[request.feature], ("supported", "contradicted"), strict=True):
            if pattern.fullmatch(fragment.text):
                labels.add(label)
                ids.append(fragment.id)
                break
    verdict = "conflict" if len(labels) > 1 else next(iter(labels), "unknown")
    return validate_reply(request, dict(requestId=request.requestId, verdict=verdict, fragmentIds=ids))


@dataclass(frozen=True)
class Outcome:
    response: RetrieveResponse
    mode: str
    degraded: bool
    tokens: int
    calls: int
    provider: str
    reason: str | None
    embedding_runs: int = 0
    embedding_joined: int = 0
    cache_hits: int = 0
    milvus_runs: int = 0


class Notes:
    def __init__(self, snapshot, mode, provider, uri, *, workers=2, cache_size=128, cache_ttl=300, max_flights=12):
        if mode not in MODES or provider not in MODELS or type(workers) is not int or workers not in (1, 2, 4):
            raise ValueError("invalid note configuration")
        if type(max_flights) is not int or not 1 <= max_flights <= 12:
            raise ValueError("invalid flight limit")
        self.snapshot, self.mode, self.provider = snapshot, mode, provider
        self.index_state = "external"
        self.embeddings = Embeddings(provider, snapshot)
        self.search = Search(uri, Collection(snapshot, self.embeddings))
        self.worker_count = workers
        self.worker = ThreadPoolExecutor(max_workers=workers, thread_name_prefix="citylens-notes")
        self.slots = asyncio.BoundedSemaphore(workers)
        self.encode_slots = asyncio.BoundedSemaphore(2)
        self.embedding_gate = Circuit("embedding_open")
        self.milvus_gate = Circuit("milvus_open")
        self.cache = VectorCache(cache_size, cache_ttl)
        self.searches, self.encodings = Flights(max_flights), Flights(max_flights)
        self._pending = set()
        self._abandoned = set()
        self.vector_runs = self.joined = self.peak_workers = 0
        self.embedding_runs = self.embedding_joined = self.cache_hits = self.milvus_runs = 0
        self.calls = self.tokens = 0
        self.closed = False
        self.graph = build_graph(snapshot, self._vectors)

    @property
    def flight(self):
        return next(iter(self.searches.active.values()), None)

    @property
    def pending(self):
        return next(iter(self._pending), None)

    @classmethod
    def from_env(cls, **options):
        snapshot = Snapshot.from_env()
        mode = os.getenv("CITYLENS_RAG_MODE", "hybrid")
        provider = configured_provider()
        uri = os.getenv("MILVUS_URI", "")
        if "workers" not in options:
            options["workers"] = int(os.getenv("CITYLENS_RAG_WORKERS", "2"))
        if mode in ("vector", "hybrid") and uri:
            # Import heavy SDK dependencies outside the first turn's deadline.
            # Do not open a connection or require index readiness during startup.
            import pymilvus  # noqa: F401
        return cls(snapshot, mode, provider, uri, **options)

    async def close(self):
        if self.closed:
            return
        self.closed = True
        await self.searches.close()
        await self.encodings.close()
        self.cache.entries.clear()
        try:
            await asyncio.gather(*(asyncio.wrap_future(f) for f in tuple(self._pending)), return_exceptions=True)
            await asyncio.get_running_loop().run_in_executor(self.worker, self.search.close)
        finally:
            self.worker.shutdown(wait=False, cancel_futures=True)

    async def _vectors(self, shops, query, meter, deadline):
        if self.closed:
            raise Unavailable("busy")
        if self.index_state in ("pending", "failed"):
            # Do not pay to embed queries before the matching collection is verified.
            raise Unavailable("index_" + self.index_state)
        if self.provider == "bailian" and not credential():
            raise Unavailable("missing_key")
        if not self.search.uri:
            raise Unavailable("missing_milvus")
        parsed = Query.parse(query)
        phrase = parsed.day + parsed.period + " ".join(parsed.terms)
        # Only the public phrase is encoded. Never add a user, shop or request identifier to this cache.
        key = (self.provider, self.embeddings.model, DIMENSION, NORMALIZATION, phrase)
        end = min(deadline - .03, time.monotonic() + MAX_RETRIEVAL_SECONDS)
        scope = key, frozenset(shops)

        async def produce(usage):
            self.vector_runs += 1
            return await self._search(tuple(shops), key, usage, end)

        def joined():
            self.joined += 1

        return await self.searches.run(scope, end, meter, produce, joined)

    async def _vector(self, key, meter, end):
        cached = self.cache.get(key)
        if cached is not None:
            self.cache_hits += 1
            meter.cache_hits += 1
            return cached

        async def produce(usage):
            self.embedding_gate.check()
            await acquire(self.encode_slots, end)
            try:
                probe = self.embedding_gate.enter()
                success = None
                try:
                    self.embedding_runs += 1
                    usage.embedding_runs += 1
                    usage.deadline = end
                    async with asyncio.timeout(end - time.monotonic()):
                        vector, = await self.embeddings.encode([key[-1]], usage)
                    vector = tuple(validate_vector(vector))
                    self.cache.put(key, vector)
                    success = True
                    return vector
                except asyncio.CancelledError:
                    if time.monotonic() >= end:
                        success = False
                    raise
                except Unavailable as exc:
                    if str(exc) not in ("missing_key", "configuration"):
                        success = False
                    raise
                except TimeoutError:
                    success = False
                    raise Unavailable("deadline") from None
                except (ValueError, TypeError, OverflowError):
                    success = False
                    raise Unavailable("embedding_response") from None
                finally:
                    self.calls += usage.calls
                    self.tokens += usage.tokens
                    self.embedding_gate.leave(probe, success)
            finally:
                self.encode_slots.release()

        def joined():
            self.embedding_joined += 1
            meter.embedding_joined += 1

        return await self.encodings.run(key, end, meter, produce, joined)

    def _release_worker(self, future):
        # Cancellation of an asyncio waiter cannot free the synchronous SDK slot.
        self._pending.remove(future)
        self._abandoned.discard(future)
        self.slots.release()

    async def _search(self, shops, key, meter, end):
        if len(self._abandoned) == self.worker_count:
            raise Unavailable("busy")
        # Reserve a half-open probe before spending a model call. Ordinary searches
        # only enter the Milvus breaker after obtaining a real worker slot.
        probe = self.milvus_gate.enter() if self.milvus_gate.resume_at else None
        success = None
        try:
            vector = await self._vector(key, meter, end)
            await acquire(self.slots, end)
            try:
                if probe is None:
                    probe = self.milvus_gate.enter()
                loop = asyncio.get_running_loop()
                future = self.worker.submit(self.search.search, shops, list(vector), end)
            except BaseException:
                self.slots.release()
                raise
            self._pending.add(future)
            self.peak_workers = max(self.peak_workers, len(self._pending))
            self.milvus_runs += 1
            meter.milvus_runs += 1
            future.add_done_callback(lambda f: loop.call_soon_threadsafe(self._release_worker, f))
            try:
                async with asyncio.timeout(end - time.monotonic()):
                    result = await asyncio.wrap_future(future)
                success = True
                return result
            except asyncio.CancelledError:
                if time.monotonic() >= end:
                    success = False
                raise
            except TimeoutError:
                success = False
                raise Unavailable("deadline") from None
            except Exception:
                success = False
                raise Unavailable("milvus") from None
            finally:
                if not future.done():
                    self._abandoned.add(future)
        finally:
            if probe is not None:
                self.milvus_gate.leave(probe, success)

    async def retrieve(self, request: RetrieveRequest, *, mode=None, started=None):
        since = time.monotonic() if started is None else started
        deadline = since + min(request.remainingMs / 1000, MAX_RETRIEVAL_SECONDS) - 0.025
        query = Query.parse(request.query)
        mode = mode or self.mode
        if mode not in MODES:
            raise ValueError("invalid retrieval mode")
        meter = Meter()
        reason = None
        if (request.snapshotVersion, request.indexVersion) != (self.snapshot.snapshot, self.snapshot.index):
            reason = "version"
        elif time.monotonic() >= deadline:
            reason = "deadline"
        if reason:
            status = "failed" if reason == "version" else "incomplete"
            shops = [dict(shopId=s, status=status, candidates=[]) for s in request.shopIds]
            mode = "keyword"
        else:
            state = dict(request=request, query=query, mode=mode, meter=meter, deadline=deadline)
            with tracing_context(enabled=False):
                out = await self.graph.ainvoke(state, config={"recursion_limit": 5})
            shops, mode, reason = out["shops"], out["mode"], out.get("reason")
        response = validate_reply(request, dict(requestId=request.requestId,
                                  snapshotVersion=request.snapshotVersion, indexVersion=request.indexVersion,
                                  shops=shops))
        return Outcome(response, mode, bool(reason), meter.tokens, meter.calls, self.provider, reason,
                       meter.embedding_runs, meter.embedding_joined, meter.cache_hits, meter.milvus_runs)

    async def serve(self, request, started):
        from fastapi.responses import JSONResponse
        from app.core.http import error

        try:
            if isinstance(request, EvidenceRequest):
                if not all(f.text in self.snapshot.texts for f in request.fragments):
                    return error(400, "invalid_request")
                return evidence(request)
            result = await self.retrieve(request, started=started)
            print(json.dumps(dict(event="retrieval", requestId=request.requestId,
                                  mode=result.mode, degraded=result.degraded, reason=result.reason,
                                  provider=result.provider, tokens=result.tokens, calls=result.calls,
                                  embeddingRuns=result.embedding_runs, embeddingJoined=result.embedding_joined,
                                  cacheHits=result.cache_hits, milvusRuns=result.milvus_runs, workers=self.worker_count,
                                  shops=len(request.shopIds),
                                  elapsedMs=round((time.monotonic()-started)*1000))), flush=True)
            return JSONResponse(result.response.model_dump(), headers={
                "X-CityLens-Retrieval": result.mode,
                "X-CityLens-Degraded": str(result.degraded).lower(),
            })
        except PermissionError:
            return error(400, "invalid_request")
        except (TypeError, ValueError):
            return error(500, "invalid_response")
