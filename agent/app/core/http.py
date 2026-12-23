"""Pre-parse service authentication, transport limits and redacted failures."""
import asyncio
import hmac
import os
import re
import time

from fastapi import Request
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute
from starlette.requests import ClientDisconnect

from app.schemas.protocol import MAX_BODY, StrictModel, decode

# Per-worker fail-fast bound. The Java entry point owns per-user admission.
MAX_IN_FLIGHT = 32
HEADERS = {"Cache-Control": "private, no-store"}
MEDIA_TYPE = re.compile(r'application/json(?:\s*;\s*charset\s*=\s*(?:utf-8|"utf-8"))?', re.I)


class Error(StrictModel):
    error: str


def error(status: int, reason: str):
    headers = HEADERS.copy()
    if status == 401:
        headers["WWW-Authenticate"] = "Bearer"
    return JSONResponse({"error": reason}, status, headers)


def credential() -> bytes | None:
    token = os.environ.get("CITYLENS_AGENT_TOKEN", "")
    return f"Bearer {token}".encode("ascii") if re.fullmatch(r"[!-~]{1,512}", token) else None


class InternalRoute(APIRoute):
    def get_route_handler(self):
        handle = super().get_route_handler()

        async def guarded(request: Request):
            request.state.received_at = time.monotonic()
            expected = credential()
            if expected is None:
                return error(503, "not_configured")
            auth = request.headers.getlist("authorization")
            if len(auth) != 1 or not hmac.compare_digest(auth[0].encode("latin1"), expected):
                return error(401, "unauthorized")
            content_types = request.headers.getlist("content-type")
            if (len(content_types) != 1 or not MEDIA_TYPE.fullmatch(content_types[0])
                    or "content-encoding" in request.headers):
                return error(415, "unsupported_media_type")
            lengths = request.headers.getlist("content-length")
            if (len(lengths) != 1 or not re.fullmatch("[0-9]{1,10}", lengths[0])
                    or "transfer-encoding" in request.headers or request.url.query):
                return error(400, "invalid_request")
            if int(lengths[0]) > MAX_BODY:
                return error(413, "too_large")
            if request.app.state.active >= MAX_IN_FLIGHT:
                return error(429, "busy")
            request.app.state.active += 1
            try:
                try:
                    raw = await asyncio.wait_for(request.body(), timeout=2.0)
                    if len(raw) != int(lengths[0]):
                        return error(400, "invalid_request")
                    # FastAPI reuses the cached body. Reject duplicate JSON keys
                    # before the normal JSON parser could keep only the last one.
                    decode(raw)
                except (ClientDisconnect, ValueError):
                    return error(400, "invalid_request")
                except TimeoutError:
                    return error(408, "read_timeout")
                response = await handle(request)
                response.headers.update(HEADERS)
                return response
            finally:
                request.app.state.active -= 1

        return guarded
