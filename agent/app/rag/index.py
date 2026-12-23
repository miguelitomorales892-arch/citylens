"""Build or verify an immutable COSINE collection. No document text goes to Milvus."""
import argparse
import asyncio
import json
import math
import os
import sys
import threading
import time

from app.rag.embedding import (BATCH, DIMENSION, Embeddings, Meter, Unavailable,
                               configured_provider, validate_vector)
from app.rag.snapshot import Snapshot

FIELDS = ("id", "shopId", "noteId", "version", "segment", "snapshotVersion", "indexVersion", "digest", "model")


def connect(uri, timeout):
    from pymilvus import MilvusClient
    return MilvusClient(uri=uri, timeout=timeout)


class Collection:
    def __init__(self, snapshot, embeddings, version=None):
        self.snapshot = snapshot
        self.version = version or snapshot.index
        self.embeddings = embeddings
        self.name = f"citylens_notes_{embeddings.provider}_{snapshot.snapshot}_{self.version}"

    def metadata(self, part):
        return {"id": part.key, "shopId": part.shopId, **part.candidate(),
                "snapshotVersion": self.snapshot.snapshot, "indexVersion": self.version,
                "digest": self.snapshot.digest, "model": self.embeddings.model}

    def verify(self, client, timeout=15.0, *, remaining=None):
        def options():
            if remaining is None:
                return dict(timeout=timeout)
            return dict(timeout=remaining(), retry_times=0, retry_on_rate_limit=False)
        schema = client.describe_collection(self.name, **options())
        fields = {field["name"]: field for field in schema["fields"]}
        index = client.describe_index(self.name, "cosine_idx", **options())
        if (set(fields) != {*FIELDS, "vector"} or not fields["id"].get("is_primary")
                or int(fields["vector"]["params"]["dim"]) != DIMENSION
                or index["metric_type"] != "COSINE" or index["field_name"] != "vector"):
            raise ValueError("incompatible collection")
        rows = client.query(self.name, filter="", output_fields=[*FIELDS, "vector"],
                            limit=len(self.snapshot.parts) + 1, consistency_level="Strong", **options())
        if len(rows) != len(self.snapshot.parts):
            raise ValueError("incomplete collection")
        vectors = {}
        for row in rows:
            part = self.snapshot.parts.get(row["id"])
            if (part is None or part.key in vectors
                    or any(row[k] != value for k, value in self.metadata(part).items())):
                raise ValueError("stale or foreign segment")
            vectors[part.key] = validate_vector([float(x) for x in row["vector"]])
        return vectors

    def create(self, client, vectors):
        from pymilvus import DataType

        schema = client.create_schema(auto_id=False, enable_dynamic_field=False)
        for name in FIELDS:
            if name == "segment":
                schema.add_field(name, DataType.INT64)
            else:
                schema.add_field(name, DataType.VARCHAR, max_length=128, is_primary=name == "id")
        schema.add_field("vector", DataType.FLOAT_VECTOR, dim=DIMENSION)
        params = client.prepare_index_params()
        params.add_index(field_name="vector", index_name="cosine_idx", index_type="FLAT", metric_type="COSINE")
        client.create_collection(self.name, schema=schema, index_params=params, timeout=60)
        rows = [dict(self.metadata(p), vector=vectors[p.key]) for p in self.snapshot.parts.values()]
        result = client.insert(self.name, rows, timeout=30)
        if result["insert_count"] != len(rows):
            raise ValueError("incomplete insert")
        client.flush(self.name, timeout=60)
        client.load_collection(self.name, timeout=60)

    async def build(self, client, meter):
        if client.has_collection(self.name, timeout=10):
            # Re-running a build is a verification, never a delete or paid re-import.
            return True
        vectors = None
        if self.version in ("i5", "i6"):
            previous = Collection(self.snapshot, self.embeddings, "i5" if self.version == "i6" else "i6")
            if client.has_collection(previous.name, timeout=10):
                vectors = previous.verify(client)
        reused = vectors is not None
        if vectors is None:
            unique = list(dict.fromkeys(part.text for part in self.snapshot.parts.values()))
            encoded = {}
            for start in range(0, len(unique), BATCH):
                chunk = unique[start:start + BATCH]
                values = await self.embeddings.encode(chunk, meter, documents=True)
                encoded.update(zip(chunk, values, strict=True))
            vectors = {p.key: encoded[p.text] for p in self.snapshot.parts.values()}
        self.create(client, vectors)
        return reused


class Search:
    """A verified SDK client per thread. Only close the entire pool once all workers have drained."""
    def __init__(self, uri, collection):
        self.uri = uri
        self.collection = collection
        self.clients = {}

    def close(self):
        while self.clients:
            _, client = self.clients.popitem()
            client.close()

    def search(self, shops, vector, deadline):
        def remaining():
            left = deadline - time.monotonic()
            if left <= 0:
                raise TimeoutError
            return min(1.0, left)

        collection = self.collection
        snapshot = collection.snapshot
        thread = threading.get_ident()
        try:
            client = self.clients.get(thread)
            if client is None:
                client = self.clients[thread] = connect(self.uri, remaining())
                collection.verify(client, remaining=remaining)
            result = {}
            for shop in shops:
                parts = snapshot.shops.get(shop, ())
                if not parts:
                    result[shop] = []
                    continue
                # Identifiers are validated positive long strings from the frozen manifest.
                rows = client.search(
                    collection.name, data=[vector], anns_field="vector", limit=len(parts),
                    filter=f'shopId == "{shop}" && digest == "{snapshot.digest}"',
                    search_params={"metric_type": "COSINE", "params": {}}, output_fields=["shopId"],
                    timeout=remaining(), consistency_level="Strong", retry_times=0, retry_on_rate_limit=False,
                )[0]
                if {r["id"] for r in rows} != {p.key for p in parts} or len(rows) != len(parts):
                    raise ValueError("scope changed")
                if any(r["entity"]["shopId"] != shop or not math.isfinite(r["distance"]) for r in rows):
                    raise ValueError("inconsistent search result")
                result[shop] = [(snapshot.parts[row["id"]], row["distance"]) for row in rows]
            return result
        except Exception:
            client = self.clients.pop(thread, None)
            if client is not None:
                client.close()
            raise Unavailable("milvus") from None


async def run_index(action, meter, collection, uri):
    snapshot = collection.snapshot
    embeddings = collection.embeddings
    client = connect(uri, 10)
    try:
        reused = await collection.build(client, meter) if action == "build" else False
        verified = collection.verify(client)
        return dict(passed=True, action=action, collection=collection.name,
                    snapshotVersion=snapshot.snapshot, indexVersion=snapshot.index, date=snapshot.date,
                    count=len(verified), skipped=snapshot.skipped, dimension=DIMENSION, metric="COSINE",
                    provider=embeddings.provider, model=embeddings.model, tokens=meter.tokens, calls=meter.calls,
                    sha256=snapshot.digest, reused=reused)
    finally:
        client.close()


async def main(action, meter):
    snapshot = Snapshot.from_env()
    collection = Collection(snapshot, Embeddings(configured_provider(), snapshot))
    return await run_index(action, meter, collection, os.environ["MILVUS_URI"])


async def initialize(notes, *, wait_seconds=120, interval=3):
    """Run one build per single-worker startup, off the server's event loop."""
    meter = Meter()
    deadline = time.monotonic() + wait_seconds

    def build():
        return asyncio.run(run_index("build", meter, notes.search.collection, notes.search.uri))

    while True:
        try:
            report = await asyncio.to_thread(build)
        except Exception as exc:
            # A cold Milvus may be listening before shards are loaded. Never
            # repeat a paid request or delete a mismatched collection on retry.
            if not meter.calls and not isinstance(exc, ValueError) and time.monotonic() < deadline:
                await asyncio.sleep(interval)
                continue
            notes.index_state = "failed"
            print(json.dumps(dict(event="notes.index", passed=False, provider=notes.provider,
                                  error=type(exc).__name__, calls=meter.calls)), flush=True)
            return
        notes.index_state = "ready"
        print(json.dumps(dict(event="notes.index", **report)), flush=True)
        return


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["build", "verify"])
    task = parser.parse_args().action
    usage = Meter()
    try:
        report = asyncio.run(main(task, usage))
    except Exception as exc:
        print(json.dumps(dict(passed=False, action=task, error=type(exc).__name__,
                              tokens=usage.tokens, calls=usage.calls)))
        sys.exit(1)
    print(json.dumps(report))
