"""One bounded OpenAI-compatible completion, without redirects or SDK retries."""
import logging
from dataclasses import dataclass
from typing import Literal

import httpx
from openai import APIConnectionError, APITimeoutError, AsyncOpenAI

from app.prompts import categories, discovery
from app.schemas.protocol import MAX_BODY, StrictModel, decode

MAX_CALLS = 4


class Decision(StrictModel):
    intent: Literal["list_categories", "clarify"]


@dataclass(frozen=True)
class Usage:
    prompt: int | None = None
    completion: int | None = None
    cached: int | None = None


def usage(message: dict) -> Usage:
    def count(field):
        value = message.get(field)
        return value if type(value) is int and 0 <= value <= 1_000_000 else None

    if not isinstance(message, dict):
        return Usage()
    return Usage(count("prompt_tokens"), count("completion_tokens"), count("prompt_cache_hit_tokens"))


def arguments(payload: dict, tool_name: str) -> dict:
    # Only accept one unambiguous tool call. Provider metadata never becomes application data.
    choices = payload.get("choices")
    if not isinstance(choices, list) or len(choices) != 1:
        raise ValueError("invalid choices")
    choice = choices[0]
    if not isinstance(choice, dict) or choice.get("finish_reason") != "tool_calls":
        raise ValueError("incomplete choice")
    msg = choice.get("message")
    if (not isinstance(msg, dict) or msg.get("role") != "assistant"
            or msg.get("content") not in ("", None) or msg.get("reasoning_content") not in ("", None)
            or msg.get("server_tool_calls") or msg.get("refusal") or msg.get("function_call")):
        raise ValueError("invalid message")
    calls = msg.get("tool_calls")
    if not isinstance(calls, list) or len(calls) != 1:
        raise ValueError("invalid tool count")
    call = calls[0]
    if not isinstance(call, dict) or call.get("type") != "function":
        raise ValueError("invalid tool")
    function = call.get("function")
    if (not isinstance(function, dict) or set(function) != {"name", "arguments"}
            or function["name"] != tool_name or not isinstance(function["arguments"], str)):
        raise ValueError("invalid function")
    return decode(function["arguments"].encode("utf-8"))


def decision(payload: dict) -> str:
    return Decision.model_validate(arguments(payload, categories.TOOL_NAME)).intent


def transport():
    return httpx.AsyncHTTPTransport(
        retries=0, trust_env=False,
        limits=httpx.Limits(max_connections=MAX_CALLS, max_keepalive_connections=MAX_CALLS),
    )


class ModelStatusError(ConnectionError):
    def __init__(self, status: int):
        super().__init__("model unavailable")
        self.status = status


def failure_reason(exc: Exception) -> str:
    # The SDK may wrap a rejected response hook in APIConnectionError. Only
    # inspect exception types and numeric status codes, never the response body.
    if isinstance(exc, APIConnectionError) and exc.__cause__ is not None:
        exc = exc.__cause__
    if isinstance(exc, ModelStatusError):
        return {401: "auth", 402: "insufficient_balance", 403: "auth",
                429: "rate_limit"}.get(exc.status, "upstream")
    if isinstance(exc, (TimeoutError, APITimeoutError, httpx.TimeoutException)):
        return "timeout"
    if isinstance(exc, (ValueError, TypeError)):
        return "invalid_response"
    return "upstream"


async def check_response(response: httpx.Response):
    # Reject on headers so the SDK cannot read or log an arbitrary error body.
    if response.status_code != 200:
        raise ModelStatusError(response.status_code)
    if (response.headers.get("content-type", "").split(";")[0].lower() != "application/json"
            or response.headers.get("content-encoding", "identity") != "identity"):
        raise ValueError("invalid model media type")


class DeepSeek:
    def __init__(self, api_key: str, *, simulated: bool):
        if simulated and api_key:
            raise ValueError("simulator cannot use live credentials")
        for name in ("openai", "httpx", "httpcore"):
            logging.getLogger(name).setLevel(logging.WARNING)
        http = httpx.AsyncClient(
            transport=transport(), trust_env=False, follow_redirects=False,
            event_hooks={"response": [check_response]},
        )
        self.client = AsyncOpenAI(
            api_key="simulation-only" if simulated else api_key,
            base_url="http://model:8080" if simulated else "https://api.deepseek.com",
            max_retries=0, timeout=httpx.Timeout(6.9, connect=2.0), http_client=http,
            organization="", project="", default_headers={"Accept-Encoding": "identity"},
        )
        # The SDK lazy-loads API resources. Do that at startup, before the first turn's deadline.
        self.completions = self.client.chat.completions.with_streaming_response

    async def close(self):
        await self.client.close()

    async def classify(self, question: str) -> dict:
        return await self._complete(question, categories, 96)

    async def discover(self, question: str) -> dict:
        return await self._complete(question, discovery, discovery.MAX_TOKENS)

    async def _complete(self, question: str, prompt, max_tokens: int) -> dict:
        async with self.completions.create(
            model="deepseek-flash", stream=False, max_tokens=max_tokens,
            messages=[{"role": "system", "content": prompt.SYSTEM}, {"role": "user", "content": question}],
            tools=[prompt.TOOL], tool_choice={"type": "function", "function": {"name": prompt.TOOL_NAME}},
            extra_body={"thinking": {"type": "disabled"}},
        ) as response:
            wire = bytearray()
            async for chunk in response.iter_bytes(chunk_size=4096):
                if len(wire) + len(chunk) > MAX_BODY:
                    raise ValueError("model response too large")
                wire.extend(chunk)
        return decode(bytes(wire))
