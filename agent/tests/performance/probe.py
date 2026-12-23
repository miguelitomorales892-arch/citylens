"""Bounded, single-run integration probe for the isolated phase-1 fixture only.

python -B probe.py                   # limits, load, read deadline, recovery
python -B probe.py --expect-down     # while the operator has stopped v2
python -B probe.py --after-restart   # once the replacement v2 is ready

Output is one redacted JSON document. The process exits nonzero on any discrepancy.
"""
import asyncio
from collections import Counter
from datetime import datetime, timezone
import json
from math import ceil
import os
from time import perf_counter
import sys

import httpx


HOST, PORT = "v2", 8000
ENDPOINTS = ("plan", "retrieve", "evidence")
FANOUT, ROUNDS, CAPACITY = 12, 30, 32
LIMIT_S = 5
VERSION = {"snapshotVersion": "s1", "indexVersion": "i1"}


class CheckFailure(Exception):
    """Messages are constants only. Never put payloads or credentials here."""


def require(ok, reason):
    if not ok:
        raise CheckFailure(reason)


def stamp():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def sample(endpoint, rid):
    ref = {"requestId": rid}
    if endpoint == "plan":
        return (
            {**ref, "question": "人均可以到120", "allowedIntents": ["find_shops"],
             "conditions": {"maxPrice": 100}},
            {**ref, "intent": "find_shops", "set": {"maxPrice": 120}, "clear": []},
        )
    if endpoint == "retrieve":
        return (
            {**ref, **VERSION, "query": "安静", "shopIds": ["101", "102"],
             "perShopLimit": 5, "remainingMs": 1000},
            {**ref, **VERSION, "shops": [
                {"shopId": "101", "status": "matched", "candidates": [
                    {"noteId": "9007199254740993", "version": "1", "segment": 0}]},
                {"shopId": "102", "status": "empty", "candidates": []},
            ]},
        )
    return (
        {**ref, "feature": "quiet", "fragments": [{"id": "f1", "text": "工作日晚餐很安静"}]},
        {**ref, "verdict": "supported", "fragmentIds": ["f1"]},
    )


def checked(response, status, expected):
    require(response.status_code == status, "unexpected_status")
    require("no-store" in response.headers.get("cache-control", ""), "missing_no_store")
    require(len(response.content) <= 32768, "oversize_reply")
    require(response.json() == expected, "response_mismatch")


async def health(client):
    checked(await client.get("/health"), 200, {"status": "ok", "mode": "fixture"})


def summary(values):
    ordered = sorted(values)
    return {name: round(ordered[ceil(len(ordered) * q) - 1], 3)
            for name, q in (("p50", .5), ("p95", .95), ("p99", .99), ("max", 1))}


async def workload(client, report, label, workers, rounds):
    """Closed workload. One outstanding request per worker, no automatic retries."""
    outcomes = Counter()
    timings = {name: [] for name in ENDPOINTS}
    peak = active = 0

    async def worker(i):
        nonlocal peak, active
        for j in range(rounds):
            route = ENDPOINTS[(i + j) % len(ENDPOINTS)]
            body, expected = sample(route, f"{label}-{i}-{j}")
            before = perf_counter()
            active += 1
            peak = max(peak, active)
            try:
                async with asyncio.timeout(LIMIT_S):
                    response = await client.post("/v2/agent/" + route, json=body)
                    checked(response, 200, expected)
                timings[route].append((perf_counter() - before) * 1000)
                outcomes["200_verified"] += 1
            except CheckFailure as exc:
                outcomes[exc.args[0]] += 1
            except (TimeoutError, httpx.HTTPError, ValueError) as exc:
                outcomes[type(exc).__name__] += 1
            finally:
                active -= 1

    started = perf_counter()
    await asyncio.gather(*(worker(i) for i in range(workers)))
    elapsed = perf_counter() - started
    report[label] = {
        "workers": workers, "peak_client_inflight": peak, "expected": workers * rounds,
        "outcomes": dict(outcomes), "elapsed_s": round(elapsed, 3),
        "verified_rps": round(outcomes["200_verified"] / elapsed, 2),
        "latency_ms_by_endpoint": {
            route: {"count": len(v), **(summary(v) if v else {})}
            for route, v in timings.items()
        },
    }
    require(outcomes["200_verified"] == workers * rounds, "workload_failed")
    require(peak == workers and all(timings.values()), "incomplete_coverage")


async def boundary_checks(client, report):
    """Keep the controlled rejections separate from normal traffic percentiles."""
    report["boundary_status"] = {}
    base, _ = sample("retrieve", "boundary")
    for name, change in (
        ("budget_zero", {"remainingMs": 0}),
        ("budget_above_max", {"remainingMs": 7001}),
        ("more_than_20_shops", {"shopIds": [str(i) for i in range(1, 22)]}),
        ("more_than_5_notes", {"perShopLimit": 6}),
    ):
        reply = await client.post("/v2/agent/retrieve", json={**base, **change})
        checked(reply, 400, {"error": "invalid_request"})
        report["boundary_status"][name] = reply.status_code
    small = await client.post("/v2/agent/retrieve", json={**base, "remainingMs": 1})
    checked(small, 200, {**VERSION, "requestId": "boundary", "shops": [
        {"shopId": sid, "status": "incomplete", "candidates": []} for sid in base["shopIds"]
    ]})
    report["boundary_status"]["one_ms_fixture_incomplete"] = small.status_code
    oversized = await client.post("/v2/agent/plan", content=b" " * 32769,
                                  headers={"Content-Type": "application/json"})
    checked(oversized, 413, {"error": "too_large"})
    report["boundary_status"]["body_32769_bytes"] = oversized.status_code


async def staged_upload(rid, ready, release):
    """100 Continue confirms that this worker entered the fixture's body reader."""
    body, expected = sample("plan", rid)
    payload = json.dumps(body).encode("ascii")
    reader, writer = await asyncio.open_connection(HOST, PORT)
    try:
        token = os.environ["CITYLENS_AGENT_TOKEN"]
        head = (
            f"POST /v2/agent/plan HTTP/1.1\r\nHost: {HOST}:{PORT}\r\n"
            f"Authorization: Bearer {token}\r\nContent-Length: {len(payload)}\r\n"
            "Expect: 100-continue\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n"
        )
        writer.write(head.encode("ascii"))
        await writer.drain()
        interim = await reader.readuntil(b"\r\n\r\n")
        require(interim.startswith(b"HTTP/1.1 100 "), "missing_continue")
        ready.set()
        start = perf_counter()
        if release is not None:
            await release.wait()
            writer.write(payload)
            await writer.drain()
        # One isolated timeout case deliberately never completes its declared body.
        raw = await reader.readuntil(b"\r\n\r\n")
        first, *rest = raw.strip().split(b"\r\n")
        fields = {k.lower(): v.strip() for k, v in (line.split(b":", 1) for line in rest)}
        length = int(fields[b"content-length"])
        require(0 < length <= 32768, "bad_reply_length")
        data = await reader.readexactly(length)
        reply = httpx.Response(int(first.split()[1]), headers=fields, content=data)
        if release is None:
            checked(reply, 408, {"error": "read_timeout"})
        else:
            checked(reply, 200, expected)
        return (perf_counter() - start) * 1000
    finally:
        writer.close()
        await writer.wait_closed()


async def capacity_check(client, report):
    """One bounded 32+1 wave on an otherwise idle, single-worker fixture."""
    release = asyncio.Event()
    ready = [asyncio.Event() for _ in range(CAPACITY)]
    async with asyncio.timeout(LIMIT_S):
        async with asyncio.TaskGroup() as group:
            for i, event in enumerate(ready):
                group.create_task(staged_upload(f"cap-{i}", event, release))
            await asyncio.gather(*(event.wait() for event in ready))
            body, _ = sample("plan", "excess")
            started = perf_counter()
            response = await client.post("/v2/agent/plan", json=body)
            release.set()
            checked(response, 429, {"error": "busy"})
            elapsed = (perf_counter() - started) * 1000
    report["capacity"] = {"accepted_verified": CAPACITY, "excess_status": 429,
                          "excess_ms": round(elapsed, 3)}


async def run(report, mode):
    async with httpx.AsyncClient(base_url=f"http://{HOST}:{PORT}", timeout=LIMIT_S,
                                 trust_env=False, follow_redirects=False) as client:
        if mode == "--expect-down":
            attempts = []
            for _ in range(3):
                try:
                    await client.get("/health")
                except httpx.ConnectError:
                    attempts.append("unreachable")
                else:
                    raise CheckFailure("still_reachable")
                await asyncio.sleep(.25)
            report["health_probes"] = attempts
            return
        require(mode in ("full", "--after-restart"), "unknown_mode")
        await health(client)
        token = os.getenv("CITYLENS_AGENT_TOKEN")
        require(token, "missing_service_credential")
        client.headers["Authorization"] = f"Bearer {token}"
        if mode == "full":
            await workload(client, report, "normal", FANOUT, ROUNDS)
            await boundary_checks(client, report)
            await capacity_check(client, report)
            async with asyncio.timeout(LIMIT_S):
                ms = await staged_upload("read-deadline", asyncio.Event(), None)
            report["read_timeout"] = {"expected_ms": 2000, "observed_ms": round(ms, 3), "status": 408}
            require(1800 <= ms < LIMIT_S * 1000, "invalid_read_deadline")
        await workload(client, report, "recovery", FANOUT, 3)
        await health(client)


def main():
    mode = sys.argv[1] if len(sys.argv) == 2 else ("full" if len(sys.argv) == 1 else "invalid")
    report = {
        "scope": "phase1-v2-fixture", "started": stamp(), "passed": False,
        "mode": mode if mode in ("full", "--expect-down", "--after-restart") else "invalid",
    }
    try:
        asyncio.run(run(report, mode))
        report["passed"] = True
    except CheckFailure as exc:
        report["failure"] = exc.args[0]
    except Exception as exc:
        report["failure"] = type(exc).__name__
    report["finished"] = stamp()
    print(json.dumps(report, indent=2))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
