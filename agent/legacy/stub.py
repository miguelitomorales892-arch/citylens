"""Local CityLens contract stub. No model calls, tools, storage or outbound requests."""

import argparse
import hmac
import json
import os
import re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_BODY = 32 * 1024
UUID = re.compile(r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
SHOP_ID = re.compile(r"[1-9][0-9]{0,18}")


def unique_object(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("duplicate JSON key")
    return obj


def validate_text(text, limit, allow_blank=False):
    if not isinstance(text, str) or len(text) > limit or (not allow_blank and not text.strip()):
        raise ValueError("invalid text")
    text.encode("utf-8")  # Reject unpaired surrogates in JSON escapes.


def reply(body):
    data = json.loads(body.decode("utf-8"), object_pairs_hook=unique_object)
    if not isinstance(data, dict) or data.keys() != {"requestId", "question", "shops"}:
        raise ValueError("invalid request")
    request_id = data["requestId"]
    if not isinstance(request_id, str) or not UUID.fullmatch(request_id):
        raise ValueError("invalid requestId")
    validate_text(data["question"], 1000)
    shops = data["shops"]
    if not isinstance(shops, list) or len(shops) > 10:
        raise ValueError("invalid shops")
    ids = set()
    for shop in shops:
        if not isinstance(shop, dict) or shop.keys() != {"id", "name", "area"}:
            raise ValueError("invalid shop")
        sid = shop["id"]
        if not isinstance(sid, str) or not SHOP_ID.fullmatch(sid) or sid in ids:
            raise ValueError("invalid shop id")
        ids.add(sid)
        validate_text(shop["name"], 100)
        validate_text(shop["area"], 100, allow_blank=True)
    return {
        "requestId": request_id,
        "answer": "联调成功，已返回首家候选门店。" if shops else "联调成功，当前没有候选门店。",
        "shopIds": [shops[0]["id"]] if shops else [],
    }


class Handler(BaseHTTPRequestHandler):
    timeout = 5

    def log_message(self, *args):
        pass  # Even a malformed request line may contain sensitive data.

    def respond(self, code, data):
        body = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if code == 401:
            self.send_header("WWW-Authenticate", "Bearer")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def send_error(self, code, message=None, explain=None):
        self.respond(code, {"error": self.responses.get(code, ("Error",))[0]})

    def do_POST(self):
        if self.path != "/v1/agent/chat":
            return self.send_error(404)
        auth = self.headers.get_all("Authorization", [])
        if len(auth) != 1 or not hmac.compare_digest(auth[0].encode("latin-1"), self.server.auth):
            return self.send_error(401)
        if (len(self.headers.get_all("Content-Type", [])) != 1
                or self.headers.get_content_type() != "application/json"
                or self.headers.get_content_charset("utf-8") != "utf-8"
                or "Content-Encoding" in self.headers):
            return self.send_error(415)
        sizes = self.headers.get_all("Content-Length", [])
        if "Transfer-Encoding" in self.headers or len(sizes) != 1 or not re.fullmatch(r"[0-9]{1,10}", sizes[0]):
            return self.send_error(400)
        length = int(sizes[0])
        if length > MAX_BODY:
            return self.send_error(413)
        try:
            raw = self.rfile.read(length)
            if len(raw) != length:
                return self.send_error(400)
            result = reply(raw)
        except (ValueError, RecursionError):
            return self.send_error(400)
        self.respond(200, result)


class LocalServer(ThreadingHTTPServer):
    def handle_error(self, request, client_address):
        pass  # Do not expose request details in tracebacks.


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    token = os.environ.get("CITYLENS_AGENT_TOKEN", "")
    if not re.fullmatch(r"[!-~]+", token):
        parser.error("Set CITYLENS_AGENT_TOKEN to a nonempty printable ASCII token without spaces")
    if not 0 <= args.port <= 65535:
        parser.error("Port must be between 0 and 65535")
    with LocalServer(("127.0.0.1", args.port), Handler) as server:
        server.auth = ("Bearer " + token).encode("ascii")
        print(server.server_port, flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
