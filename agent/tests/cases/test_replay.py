"""Fail-closed HTTP replay. Run only against the private deployment, never production."""
import os
from http.client import HTTPConnection
from urllib.parse import urlsplit

import pytest

from sample_catalog import CASES, IDS, PROBES, decode


@pytest.fixture(scope="session")
def destination():
    token = os.getenv("CITYLENS_AGENT_TOKEN")
    url = urlsplit(os.getenv("CITYLENS_AGENT_URL", ""))
    if not token or url.scheme != "http" or not url.hostname or url.username is not None:
        pytest.fail("请指定内部 CITYLENS_AGENT_URL 和 CITYLENS_AGENT_TOKEN", pytrace=False)
    if url.path not in ("", "/") or url.query or url.fragment:
        pytest.fail("内部服务地址不能包含路径、查询或片段", pytrace=False)
    # Keep the bearer out of pytest's captured fixture values and failure messages.
    return url.hostname, url.port or 80


def post(destination, endpoint, payload):
    # No redirects, system proxies or automatic retries with a private service credential.
    conn = HTTPConnection(*destination, timeout=5)
    try:
        conn.request("POST", "/v2/agent/" + endpoint, payload, {
            "Authorization": "Bearer " + os.environ["CITYLENS_AGENT_TOKEN"],
            "Content-Type": "application/json",
        })
        response = conn.getresponse()
        body = response.read(32769)
        if len(body) > 32768 or response.getheader("Content-Type", "").split(";")[0] != "application/json":
            pytest.fail("协议响应非 JSON 或超过 32 KiB", pytrace=False)
        if "no-store" not in response.getheader("Cache-Control", ""):
            pytest.fail("响应缺少 no-store", pytrace=False)
        return response.status, decode(body)
    finally:
        conn.close()


def check_case(case_id, send):
    """Public, hand-authored probes only. No dialogue or actor is serialized."""
    for i, key in enumerate(CASES[case_id]["checks"], start=1):
        probe = PROBES[key]
        wire, expected = probe.wire(f"case-{case_id}-{i}")
        status, received = send(probe.endpoint, wire)
        assert status == probe.status, (case_id, key, status)
        if received != expected:
            pytest.fail(f"{case_id}/{key} 的响应与独立协议预期不符", pytrace=False)


@pytest.mark.parametrize("case_id", IDS)
def test_phase1_http(case_id, destination):
    check_case(case_id, lambda endpoint, wire: post(destination, endpoint, wire))
