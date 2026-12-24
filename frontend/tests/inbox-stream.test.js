import test from "node:test";
import assert from "node:assert/strict";
import { createApi } from "../scripts/api.js";
import { followInbox } from "../scripts/inbox-stream.js";

const first = "7123600000000000050";
const next = "7123600000000000051";
const last = "7123600000000000052";
const ready = (id) => "event:ready\r\nid:" + id + "\r\ndata:{\"unread\":3}\r\n\r\n";
const incoming = (id, bodyId = id) => "id:" + id + "\r\nevent:inbox\r\ndata:{\"id\":" +
  bodyId + ",\"kind\":\"SECKILL\",\"memo\":\"测试\"}\r\n\r\n";

// 每个字节分开送达，让换行、中文和长编号均跨块传输，断线时丢弃尚未结束的半条消息。
function stream(text) {
  return new Response(new ReadableStream({
    start(controller) {
      for (const byte of new TextEncoder().encode(text)) controller.enqueue(Uint8Array.of(byte));
      controller.close();
    },
  }), { headers: { "Content-Type": "text/event-stream" } });
}

async function run(replies, options = {}) {
  const calls = [];
  const cursor = [];
  const counts = [];
  const rows = [];
  const controller = new AbortController();
  const api = createApi({
    tokenProvider: () => "owner-only",
    onUnauthorized() {},
    async fetchImpl(url, request) {
      calls.push({ url, request });
      const response = replies.shift();
      if (!response) controller.abort();
      return typeof response === "function" ? response(request, controller) : response;
    },
  });
  await followInbox({
    api, signal: controller.signal, retryMs: 0,
    onCursor: (value) => cursor.push(value),
    onReady: (count) => counts.push(count),
    onMessage: (row) => rows.push(row),
    ...options,
  });
  return { calls, cursor, counts, rows };
}

test("消息首连不带游标，断线携带最后完整消息编号，忽略心跳、订单事件和重复推送", async () => {
  const { calls, cursor, counts, rows } = await run([
    stream(ready(first) + ":heartbeat\r\n\r\nevent:reservation\ndata:ignored\n\n" +
      incoming(next) + incoming(next) + incoming(last).slice(0, -4)),
    stream(ready(next) + incoming(next) + incoming(last)),
    new Response("", { status: 403 }),
  ]);
  assert.deepEqual(calls.map((entry) => entry.url), [
    "/api/inbox/events", "/api/inbox/events?after=" + next, "/api/inbox/events?after=" + last,
  ]);
  assert.ok(calls.every(({ request }) => request.headers.authorization === "owner-only" &&
    request.headers.Accept === "text/event-stream" && request.cache === "no-store"));
  assert.deepEqual(cursor, [first, next, last]);
  assert.deepEqual(counts, [3, 3]);
  assert.deepEqual(rows.map((row) => row.id), [next, last]);
  assert.equal(rows[1].memo, "测试");
});

test("零游标保留，消息头和正文编号不一致时从先前可靠位置重新接收", async () => {
  const { calls, rows } = await run([
    stream(ready("0") + incoming(next, last)),
    stream(ready("0") + incoming(next)),
    new Response("", { status: 401 }),
  ], { after: "0" });
  assert.equal(calls[0].url, "/api/inbox/events?after=0");
  assert.equal(calls[1].url, "/api/inbox/events?after=0");
  assert.deepEqual(rows.map((row) => row.id), [next]);
});

test("站内信鉴权 503 不改游标，恢复后从原游标续读，明确 401 停止", async () => {
  const { calls, cursor, rows } = await run([
    new Response("private-body", { status: 503, headers: { "X-CityLens-Auth": "unavailable" } }),
    stream(ready(first) + incoming(next)), new Response("", { status: 401 }),
  ], { after: first });
  assert.deepEqual(calls.map(({ url }) => url), [first, first, next].map(id => "/api/inbox/events?after=" + id));
  assert.ok(calls.every(({ request }) => request.method === "GET"));
  assert.deepEqual(cursor, [next]);
  assert.deepEqual(rows.map(row => row.id), [next]);
});

test("离开页面或切换账号后，即使旧流还送来数据也不能推进游标、展示或重连", async () => {
  for (const changeAccount of [false, true]) {
    let active = true;
    const outcome = await run([(request, controller) => {
      if (changeAccount) active = false;
      else controller.abort();
      return stream(ready(first) + incoming(next));
    }], { active: () => active });
    assert.equal(outcome.calls.length, 1);
    assert.deepEqual(outcome.cursor, []);
    assert.deepEqual(outcome.rows, []);
  }
});

test("无响应超时仍使用原有游标，两个页面独立连接，分别补齐离线期间的消息", async () => {
  const stall = ({ signal }) => new Response(new ReadableStream({
    start(controller) {
      signal.addEventListener("abort", () => controller.error(signal.reason), { once: true });
    },
  }), { headers: { "Content-Type": "text/event-stream" } });
  const [a, b] = await Promise.all([first, next].map((after) => run([
    stall, stream(ready(after) + incoming(last)), new Response("", { status: 401 }),
  ], { after, streamTimeout: 15 })));
  assert.equal(a.calls[0].request.signal.aborted, true);
  assert.equal(a.calls[1].url, "/api/inbox/events?after=" + first);
  assert.equal(b.calls[1].url, "/api/inbox/events?after=" + next);
  assert.equal(a.rows[0].id, last);
  assert.equal(b.rows[0].id, last);
});
