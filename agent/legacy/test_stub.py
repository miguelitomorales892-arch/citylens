"""Run with python -B agent/legacy/test_stub.py. All traffic stays on loopback."""

import http.client
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import unittest
import uuid

HERE = Path(__file__).resolve().parent
COMMAND = [sys.executable, "-B", str(HERE / "stub.py"), "--port", "0"]
ENDPOINT = "/v1/agent/chat"
SHOP = {"id": "9", "name": "示例门店", "area": ""}
DATA = {"requestId": str(uuid.uuid4()).upper(), "question": "附近有什么？", "shops": [SHOP]}


def encode(obj):
    return json.dumps(obj, ensure_ascii=False).encode("utf-8")


class StubTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.token = secrets.token_urlsafe(24)
        env = {**os.environ, "CITYLENS_AGENT_TOKEN": cls.token}
        cls.process = subprocess.Popen(COMMAND, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        cls.addClassCleanup(cls.stop)
        line = cls.process.stdout.readline().strip()
        if not line.isdigit():
            raise AssertionError("missing numeric port")
        cls.port = int(line)

    @classmethod
    def stop(cls):
        cls.process.terminate()
        out, err = cls.process.communicate(timeout=5)
        if out or err:
            raise AssertionError("stub emitted unexpected logs")

    def post(self, body, expected=400, *, auth=True, mime="application/json", path=ENDPOINT):
        headers = {"Content-Type": mime}
        if auth:
            headers["Authorization"] = "Bearer " + (self.token if auth is True else "invalid")
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        try:
            conn.request("POST", path, body if isinstance(body, bytes) else encode(body), headers)
            response = conn.getresponse()
            self.assertEqual(response.status, expected)
            self.assertEqual(response.headers.get_content_type(), "application/json")
            raw = response.read()
            self.assertFalse(self.token.encode() in raw)
            self.assertNotIn(DATA["question"].encode(), raw)
            return json.loads(raw)
        finally:
            conn.close()

    def test_token_required_at_startup(self):
        env = os.environ.copy()
        env.pop("CITYLENS_AGENT_TOKEN", None)
        result = subprocess.run(COMMAND, env=env, capture_output=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, b"")
        self.assertIn(b"CITYLENS_AGENT_TOKEN", result.stderr)

    def test_auth_route_and_media_type(self):
        self.post(DATA, 401, auth=False)
        self.post(DATA, 401, auth="wrong")
        self.post(DATA, 404, path="/v1/agent/other")
        self.post(DATA, 415, mime="text/plain")
        self.post(DATA, 415, mime="application/json; charset=iso-8859-1")

    def test_valid_limits_and_response(self):
        shops = [dict(SHOP, id="9" * 19, name="店" * 100, area="区" * 100)]
        shops.extend(dict(SHOP, id=str(i)) for i in range(1, 10))
        for candidates in [[], [SHOP], shops]:
            data = dict(DATA, question="问" * 1000, shops=candidates)
            result = self.post(data, 200, mime="application/json; charset=UTF-8")
            self.assertEqual(set(result), {"answer", "requestId", "shopIds"})
            self.assertEqual(result["requestId"], data["requestId"])
            self.assertTrue(result["answer"].startswith("联调"))
            self.assertLessEqual(len(result["answer"]), 4000)
            self.assertEqual(result["shopIds"], [s["id"] for s in candidates[:1]])

    def test_request_size_and_json(self):
        exactly = encode(DATA).ljust(32768, b" ")
        self.post(exactly, 200)
        self.post(exactly + b" ", 413)
        for raw in [b"", b"[]", b"\xff", b"{", b"null", b'{"question":"x",'+encode(DATA)[1:],
                    json.dumps(dict(DATA, question="\ud800")).encode()]:
            self.post(raw)

    def test_request_fields(self):
        for key in DATA:
            self.post({k: v for k, v in DATA.items() if k != key})
        self.post(dict(DATA, extra=1))
        for bad in [None, 1, "bad", uuid.uuid4().hex, DATA["requestId"] + "\n"]:
            self.post(dict(DATA, requestId=bad))
        for bad in ["", " \n\t", "问" * 1001, None, 1]:
            self.post(dict(DATA, question=bad))
        for bad in [None, {}, [None], [SHOP, dict(SHOP, area="另一区")],
                    [dict(SHOP, id=str(i)) for i in range(1, 12)]]:
            self.post(dict(DATA, shops=bad))

    def test_shop_fields(self):
        for key in SHOP:
            self.post(dict(DATA, shops=[{k: v for k, v in SHOP.items() if k != key}]))
        self.post(dict(DATA, shops=[dict(SHOP, extra=True)]))
        for value in [0, True, "", "0", "01", "-1", "1.0", "1\n", "１２", "9" * 20]:
            self.post(dict(DATA, shops=[dict(SHOP, id=value)]))
        for value in [None, 7, "", "\u3000", "店" * 101]:
            self.post(dict(DATA, shops=[dict(SHOP, name=value)]))
        for value in [None, 7, "区" * 101]:
            self.post(dict(DATA, shops=[dict(SHOP, area=value)]))

    def test_openapi(self):
        spec = json.loads((HERE / "openapi.json").read_text(encoding="utf-8"))
        operation = spec["paths"][ENDPOINT]["post"]
        self.assertEqual(operation["security"], [{"agentBearer": []}])
        schemas = spec["components"]["schemas"]
        self.assertEqual(set(schemas["ChatRequest"]["required"]), set(DATA))
        self.assertEqual(set(schemas["Shop"]["required"]), set(SHOP))
        response = self.post(DATA, 200)
        self.assertEqual(set(schemas["ChatResponse"]["required"]), set(response))


if __name__ == "__main__":
    unittest.main()
