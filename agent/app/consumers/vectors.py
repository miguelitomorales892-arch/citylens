"""Disjoint Milvus collections for local, opt-in and synthetic note indexes."""
from contextlib import contextmanager
import json
import math
import os
import time

from app.rag.embedding import DIMENSION, offline
from app.rag.index import connect
from app.rag.snapshot import TERMS

COLLECTION = ("citylens_notes_daily_delta14_i14" if os.getenv("CITYLENS_NOTE_DAILY") == "true"
              else "citylens_notes_test_delta14_i14")
FIELDS = ("id", "noteId", "shopId", "version", "digest")


def relevant(query, text):
    # A matching day and period alone can exceed the cosine threshold.
    return query.eligible(text) and any(term in text for f in query.features for term in TERMS[f])


def _options(end):
    left = end - time.monotonic()
    if left <= 0:
        raise TimeoutError
    return dict(timeout=left, retry_times=0, retry_on_rate_limit=False)


@contextmanager
def _client(end):
    uri = os.getenv("MILVUS_URI")
    if uri != "http://milvus:19530":
        raise ValueError("private vector store unavailable")
    client = connect(uri, min(1.0, _options(end)["timeout"]))
    try:
        yield client
    finally:
        client.close()


def _prepare(client, end):
    from pymilvus import DataType

    if not client.has_collection(COLLECTION, **_options(end)):
        schema = client.create_schema(auto_id=False, enable_dynamic_field=False)
        for field in FIELDS:
            schema.add_field(field, DataType.VARCHAR, max_length=128, is_primary=field == "id")
        schema.add_field("vector", DataType.FLOAT_VECTOR, dim=DIMENSION)
        client.create_collection(COLLECTION, schema=schema, **_options(end))
    # Creating a collection and its index are separate RPCs. Resume an
    # interrupted first delivery only on our exact schema with no indexes.
    description = client.describe_collection(COLLECTION, **_options(end))
    fields = {f["name"]: f for f in description["fields"]}
    if (description["collection_name"] != COLLECTION or description["auto_id"]
            or description["enable_dynamic_field"] or description.get("functions")
            or set(fields) != {*FIELDS, "vector"} or not fields["id"].get("is_primary")
            or any(f.get("nullable") or f.get("is_partition_key") for f in fields.values())
            or any(fields[k]["type"] != DataType.VARCHAR or int(fields[k]["params"]["max_length"]) != 128
                   for k in FIELDS)
            or fields["vector"]["type"] != DataType.FLOAT_VECTOR
            or int(fields["vector"]["params"]["dim"]) != DIMENSION):
        raise ValueError("incompatible collection")
    indexes = client.list_indexes(COLLECTION, **_options(end))
    if indexes == []:
        params = client.prepare_index_params()
        params.add_index(field_name="vector", index_name="cosine_idx", index_type="FLAT", metric_type="COSINE")
        client.create_index(COLLECTION, params, **_options(end))
    elif indexes != ["cosine_idx"]:
        raise ValueError("foreign index")
    index = client.describe_index(COLLECTION, "cosine_idx", **_options(end))
    if not index or index["metric_type"] != "COSINE" or index["field_name"] != "vector":
        raise ValueError("incompatible index")
    client.load_collection(COLLECTION, **_options(end))


def _same(row, expected):
    return (row is not None and all(row[f] == expected[f] for f in FIELDS)
            and all(math.isclose(float(x), y, abs_tol=1e-6)
                    for x, y in zip(row["vector"], expected["vector"], strict=True)))


def reconcile(notes, end):
    """Repair missing or changed rows and purge any interrupted attempts by note ID."""
    expected = {p.key: dict(id=p.key, noteId=p.noteId, shopId=p.shopId, version=p.version,
                            digest=n.digest(), vector=offline(p.text)) for n in notes for p in n.parts()}
    scope = "noteId in " + json.dumps([n.noteId for n in notes])

    def read():
        rows = client.query(COLLECTION, filter=scope, output_fields=[*FIELDS, "vector"],
                            limit=161, consistency_level="Strong", **_options(end))
        # At most two sets of eight segments per note (old and interrupted).
        values = {r["id"]: r for r in rows}
        if len(values) != len(rows) or len(rows) > 160:
            raise ValueError("unexpected vector scope")
        return values

    with _client(end) as client:
        _prepare(client, end)
        current = read()
        repairs = [row for key, row in expected.items() if not _same(current.get(key), row)]
        obsolete = current.keys() - expected.keys()
        if obsolete:
            client.delete(COLLECTION, ids=sorted(obsolete), **_options(end))
        if repairs:
            client.upsert(COLLECTION, data=repairs, **_options(end))
        if obsolete or repairs:
            current = read()
        if current.keys() != expected.keys() or any(not _same(current[k], row) for k, row in expected.items()):
            raise ValueError("unverified vectors")


def search(shops, query, end):
    """Rank only the exact keys and content digests in the committed SQLite view."""
    vector = offline(query.text)
    rankings = {}
    with _client(end) as client:
        for shop, parts in shops.items():
            if not parts:
                rankings[shop] = []
                continue
            rows = client.search(
                COLLECTION, data=[vector], anns_field="vector", limit=len(parts),
                filter=f'shopId == "{shop}" && id in ' + json.dumps(list(parts)),
                search_params={"metric_type": "COSINE", "params": {}}, output_fields=["shopId", "digest"],
                consistency_level="Strong", **_options(end),
            )[0]
            if len(rows) != len(parts) or {r["id"] for r in rows} != parts.keys():
                raise ValueError("incomplete vector scope")
            ranked = []
            for row in rows:
                part, digest = parts[row["id"]]
                if (row["entity"]["shopId"] != shop or row["entity"]["digest"] != digest
                        or not math.isfinite(row["distance"])):
                    raise ValueError("inconsistent vector result")
                if row["distance"] >= .25 and relevant(query, part.text):
                    ranked.append(part)
            rankings[shop] = ranked
    return rankings
