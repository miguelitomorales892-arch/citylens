"""Only public phrases and synthetic vectors. Never contact a provider or vector database."""
import asyncio
import threading
import time

import pytest

from app.rag.embedding import Meter, Unavailable, offline
from app.rag.service import Notes
from app.rag.snapshot import Export, Snapshot
from app.schemas.protocol import RetrieveRequest


def service(**options):
    snapshot = Snapshot(Export(snapshotVersion="s6", indexVersion="i6", date="2026-12-22",
        fragments=[dict(shopId=str(i), noteId=str(i + 20), version="1", segment=0, text="晚餐很安静")
                   for i in range(1, 13)]), "i6")
    svc = Notes(snapshot, "hybrid", "test", "memory", **options)
    svc.search.search = lambda shops, vector, end: {
        shop: [(snapshot.shops[shop][0], .9)] for shop in shops}
    return svc


def request(shop, query="晚餐安静", budget=6900):
    return RetrieveRequest(requestId="test-" + str(shop), shopIds=[str(shop)], query=query,
                           remainingMs=budget, perShopLimit=5, snapshotVersion="s6", indexVersion="i6")


def test_distinct_shops_share_only_the_embedding_and_account_once():
    async def run():
        svc = service()
        sent = []

        async def encode(texts, meter):
            sent.append(texts)
            meter.calls += 1
            await asyncio.sleep(.025)
            meter.tokens += 3
            return [offline(texts[0])]

        svc.embeddings.encode = encode
        try:
            results = await asyncio.gather(*(svc.retrieve(request(i)) for i in range(1, 13)))
            assert all(r.mode == "hybrid" and not r.degraded for r in results)
            assert [r.response.shops[0].candidates[0].noteId for r in results] == list(map(str, range(21, 33)))
            assert sum(r.calls for r in results) == len(sent) == 1
            assert sum(r.tokens for r in results) == 3
            assert svc.embedding_runs == 1 and svc.embedding_joined == 11 and svc.milvus_runs == 12
            assert (await svc.retrieve(request(2, "晚餐 安静"))).calls == 0
            assert sent == [["晚餐安静"]] and svc.cache_hits == 1 and svc.milvus_runs == 13
            assert (await svc.retrieve(request(3, "午餐安静"))).calls == 1
            with pytest.raises(PermissionError):
                await svc._vectors(["1"], "安静 订单123", Meter(), time.monotonic()+2)
            assert len(sent) == 2
        finally:
            await svc.close()
    asyncio.run(run())


def test_circuit_breakers_open_independently_and_allow_one_recovery_probe():
    async def run():
        svc = service(cache_size=0)
        original = svc.search.search
        probes = []

        def fail(*args):
            raise Unavailable("milvus")

        try:
            svc.search.search = fail
            for _ in range(3):
                assert (await svc.retrieve(request(1))).reason == "milvus"
            assert (await svc.retrieve(request(1))).reason == "milvus_open"
            assert svc.embedding_runs == 3
            svc.search.search = original
            svc.milvus_gate.resume_at = time.monotonic()-1
            assert (await svc.retrieve(request(2))).mode == "hybrid"

            async def encode(texts, meter):
                probes.append(texts)
                if len(probes) <= 3:
                    raise Unavailable("embedding_http")
                await asyncio.sleep(.05)
                return [offline(texts[0])]

            svc.embeddings.encode = encode
            for _ in range(3):
                assert (await svc.retrieve(request(1))).reason == "embedding_http"
            assert (await svc.retrieve(request(1))).reason == "embedding_open"
            svc.embedding_gate.resume_at = time.monotonic()-1
            results = await asyncio.gather(svc.retrieve(request(1)), svc.retrieve(request(2, "包厢")))
            assert {r.reason for r in results} == {None, "embedding_open"} and len(probes) == 4
            assert (await svc.retrieve(request(3))).mode == "hybrid"
        finally:
            await svc.close()
    asyncio.run(run())


@pytest.mark.parametrize("workers", [1, 2, 4])
def test_sdk_slots_survive_cancel_and_timeout_until_threads_exit(workers):
    async def run():
        svc = service(workers=workers)
        release = threading.Event()
        started = []
        original = svc.search.search

        def slow(*args):
            started.append(args[0])
            release.wait(2)
            return original(*args)

        svc.search.search = slow
        try:
            jobs = [asyncio.create_task(svc.retrieve(request(i+1, budget=600))) for i in range(workers)]
            async with asyncio.timeout(1):
                while len(started) < workers:
                    await asyncio.sleep(.005)
            for task in jobs[:max(1, workers-1)]:
                task.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await task
            if workers > 1:
                assert (await jobs[-1]).reason == "deadline"
            assert (await svc.retrieve(request(10, "包间", budget=300))).reason == "busy"
            assert svc.embedding_runs == 1  # no fresh paid query while all SDK threads are stuck
            assert len(started) == svc.peak_workers == workers
        finally:
            release.set()
            await svc.close()
        assert svc.pending is None and svc.flight is None
    asyncio.run(run())


def test_cache_is_local_bounded_expires_and_is_versioned(monkeypatch):
    async def run():
        svc = service(cache_size=2, cache_ttl=300)
        other = service()
        try:
            for word in ("安静", "包厢", "安静", "看书"):
                assert (await svc.retrieve(request(1, word))).mode == "hybrid"
            assert len(svc.cache.entries) == 2 and svc.cache_hits == 1
            assert (await svc.retrieve(request(1, "包厢"))).cache_hits == 0
            assert (await other.retrieve(request(1, "包厢"))).cache_hits == 0
            key = next(reversed(svc.cache.entries))
            end, vector = svc.cache.entries[key]
            assert 0 < end - time.monotonic() <= 300 and isinstance(vector, tuple)
            svc.cache.entries[key] = (time.monotonic()-1, vector)
            assert (await svc.retrieve(request(1, "包厢"))).cache_hits == 0
            monkeypatch.setattr(svc.embeddings, "model", "another-version")
            assert (await svc.retrieve(request(1, "包厢"))).cache_hits == 0
            monkeypatch.setattr("app.rag.service.NORMALIZATION", "another-normalizer")
            assert (await svc.retrieve(request(1, "包厢"))).cache_hits == 0
            assert svc.embedding_runs == 7 and svc.cache_hits == 1
        finally:
            await svc.close()
            await other.close()
        assert not svc.cache.entries and not other.cache.entries
    asyncio.run(run())


def test_embedding_parallelism_is_bounded_without_blocking_cache_hits():
    async def run():
        svc = service()
        release = asyncio.Event()
        sent = []

        async def slow(texts, meter):
            sent.append(texts)
            await release.wait()
            return [offline(texts[0])]

        try:
            await svc.retrieve(request(1))
            svc.embeddings.encode = slow
            jobs = [asyncio.create_task(svc.retrieve(request(i+1, phrase)))
                    for i, phrase in enumerate(("包厢", "看书"))]
            async with asyncio.timeout(2):
                while len(sent) < 2:
                    await asyncio.sleep(.005)
            cached = await svc.retrieve(request(2))
            assert cached.cache_hits == 1 and cached.mode == "hybrid"
            assert (await svc.retrieve(request(3, "包间"))).reason == "busy"
            assert len(sent) == 2 and not svc.embedding_gate.failures
            release.set()
            assert all(r.mode == "hybrid" for r in await asyncio.gather(*jobs))
        finally:
            release.set()
            await svc.close()
    asyncio.run(run())


def test_cancelling_owner_transfers_usage_to_surviving_scope():
    async def run():
        svc = service()
        release, started = asyncio.Event(), asyncio.Event()

        async def encode(texts, meter):
            meter.calls += 1
            started.set()
            await release.wait()
            meter.tokens += 7
            return [offline(texts[0])]

        svc.embeddings.encode = encode
        try:
            owner = asyncio.create_task(svc.retrieve(request(1)))
            await asyncio.wait_for(started.wait(), 1)
            follower = asyncio.create_task(svc.retrieve(request(2)))
            async with asyncio.timeout(1):
                while not svc.embedding_joined:
                    await asyncio.sleep(.005)
            owner.cancel()
            with pytest.raises(asyncio.CancelledError):
                await owner
            release.set()
            result = await follower
            assert result.calls == svc.calls == 1 and result.tokens == svc.tokens == 7
            assert result.response.shops[0].candidates[0].noteId == "22"
            assert svc.flight is None and svc.pending is None and not svc.encodings.active
        finally:
            release.set()
            await svc.close()
    asyncio.run(run())


def test_sdk_deadline_is_capped_and_shrinks_with_the_caller_budget():
    async def run():
        svc = service()
        original = svc.search.search
        deadlines = []

        def search(shops, vector, end):
            deadlines.append(end)
            return original(shops, vector, end)

        svc.search.search = search
        try:
            for budget in (6900, 600):
                start = time.monotonic()
                assert (await svc.retrieve(request(1, budget=budget), started=start)).mode == "hybrid"
                assert abs(deadlines[-1] - start - (min(3200, budget) / 1000 - .055)) < .001
            short = await svc.retrieve(request(3, budget=50))
            assert short.reason == "deadline" and len(deadlines) == 2
        finally:
            await svc.close()
    asyncio.run(run())
