"""Test-image-only DeepSeek double. Run on an isolated network as model:8080."""
import json
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from app.graph.categories import PUBLIC
from app.prompts import categories, discovery
from app.schemas.discovery import extract
from app.schemas.protocol import decode

MODES = {"ok", "clarify", "malformed", "duplicate", "timeout", "401", "402", "403", "429", "fail", "invalid", "redirect", "drift"}
stats = dict(mode="ok", delayMs=0, calls=0, active=0, invalid=0)
lock = threading.Lock()


def expected(body):
    messages = body.get("messages")
    if (not isinstance(messages, list) or len(messages) != 2
            or not isinstance(messages[1], dict)):
        return False
    question = messages[1].get("content")
    if not isinstance(question, str):
        return False
    if PUBLIC.fullmatch(question):
        prompt, cap, args = categories, 96, {"intent": "list_categories"}
    else:
        try:
            args = extract(question)
        except ValueError:
            return False
        if args["intent"] != "find_shops":
            return False
        prompt, cap = discovery, discovery.MAX_TOKENS
    if body != {
        "model": "deepseek-flash", "stream": False, "max_tokens": cap,
        "messages": [{"role": "system", "content": prompt.SYSTEM}, {"role": "user", "content": question}],
        "tools": [prompt.TOOL], "tool_choice": {"type": "function", "function": {"name": prompt.TOOL_NAME}},
        "thinking": {"type": "disabled"},
    }:
        return False
    return prompt.TOOL_NAME, args


class Simulator(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(5)

    def log_message(self, *_):
        pass  # Never print headers, request paths, bodies or marker strings.

    def reply(self, status, body):
        wire = body if isinstance(body, bytes) else json.dumps(body).encode()
        try:
            self.send_response(status)
            if status == 307:
                self.send_header("Location", "/must-not-follow")
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(wire)))
            self.end_headers()
            self.wfile.write(wire)
        except OSError:
            pass  # Timeout and restart tests deliberately disconnect the caller.

    def do_GET(self):
        if self.path == "/health":
            return self.reply(200, {"status": "ok"})
        if self.path == "/stats":
            with lock:
                snapshot = stats.copy()
            return self.reply(200, snapshot)
        return self.reply(404, {})

    def do_POST(self):
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 1 <= size <= 32768:
                raise ValueError
            body = decode(self.rfile.read(size))
        except (ValueError, OSError):
            return self.reply(400, {})
        if self.path == "/control":
            return self.control(body)
        if self.path != "/chat/completions":
            return self.reply(404, {})
        valid = self.headers.get_all("Authorization") == ["Bearer simulation-only"] and expected(body)
        with lock:
            stats["calls"] += 1
            if valid:
                stats["active"] += 1
            else:
                stats["invalid"] += 1
            mode, delay = stats["mode"], stats["delayMs"]
        if not valid:
            return self.reply(400, {})
        try:
            time.sleep(9 if mode == "timeout" else delay / 1000)
            if mode in ("401", "402", "403", "429"):
                return self.reply(int(mode), {})
            if mode in ("fail", "redirect"):
                return self.reply(502 if mode == "fail" else 307, {})
            if mode == "malformed":
                return self.reply(200, b'{"choices":')
            tool_name, result = valid
            if mode == "clarify":
                result = {"intent": "clarify"}
                if tool_name == discovery.TOOL_NAME:
                    result.update(set={}, clear=[])
            if mode == "drift":
                changes = result.setdefault("set", {})
                changes["maxPrice"] = (changes.get("maxPrice", 0) + 1) % 100000
            args = json.dumps(result)
            if mode == "duplicate":
                args = '{"intent":"clarify","intent":"list_categories"}'
            if mode == "invalid":
                args = '{"intent":"pay","orderId":"PRIVATE_SIMULATED_MARKER"}'
            tool = {"type": "function", "id": "simulated",
                    "function": {"name": tool_name, "arguments": args}}
            msg = {"role": "assistant", "content": None, "tool_calls": [tool]}
            return self.reply(200, {
                "choices": [{"index": 0, "message": msg, "finish_reason": "tool_calls"}],
                "usage": {"prompt_tokens": 100, "completion_tokens": 12, "prompt_cache_hit_tokens": 0},
            })
        finally:
            with lock:
                stats["active"] -= 1

    def control(self, body):
        with lock:
            mode = body.get("mode", stats["mode"])
            delay = body.get("delayMs", stats["delayMs"])
            reset = body.get("reset", False)
            if (set(body) - {"mode", "delayMs", "reset"} or not isinstance(mode, str)
                    or mode not in MODES or type(delay) is not int or not 0 <= delay <= 15000
                    or type(reset) is not bool):
                status = 400
            elif reset and stats["active"]:
                status = 409
            else:
                status = 200
                if reset:
                    stats.update(calls=0, invalid=0)
                stats.update(mode=mode, delayMs=delay)
            snapshot = stats.copy()
        return self.reply(status, snapshot)


if __name__ == "__main__":
    if os.getenv("LLM_API_KEY") or os.getenv("LLM_API_KEY_FILE") or os.getenv("CITYLENS_AGENT_TOKEN"):
        raise SystemExit("Do not inject credentials into the model simulator")
    with ThreadingHTTPServer(("0.0.0.0", 8080), Simulator) as server:
        server.serve_forever()
