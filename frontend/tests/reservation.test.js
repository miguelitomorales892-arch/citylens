import test from "node:test";
import assert from "node:assert/strict";
import { createApi } from "../scripts/api.js";
import {
  followReservation,
  isNewReservation,
  reservationMessages,
} from "../scripts/reservation.js";

// 两个订单号码转成 Number 后会变成同一个数。把长整数直接放进响应文本，
// 验证查询和推送都走了项目已有的无损解析路径，而非提前转成安全字符串绕过测试。
const id = "673265338015547408";
const other = "673265338015547409";
const path = "/api/voucher-order/requests/" + id;
function status(state, version, order = id) {
  return '{"order_id":' + order + ',"state":"' + state + '","version":' + version + '}';
}
function snapshot(state, version) {
  return new Response('{"success":true,"data":' + status(state, version) + "}");
}
function events(text) {
  // 每字节一个块，同时覆盖中文字符、CRLF、数字和 JSON 被拆分的情况。
  const body = new ReadableStream({
    start(controller) {
      for (const byte of new TextEncoder().encode(text)) {
        controller.enqueue(Uint8Array.of(byte));
      }
      controller.close();
    },
  });
  return new Response(body, { headers: { "Content-Type": "text/event-stream;charset=UTF-8" } });
}

function run(responses, options = {}) {
  const calls = [];
  const changes = [];
  const errors = [];
  const controller = new AbortController();
  const api = createApi({
    tokenProvider: () => "owner-session",
    onUnauthorized() {},
    fetchImpl: async (url, request) => {
      calls.push({ url, request });
      const next = responses.shift();
      // 意外多发请求时立即结束订阅，避免错误重试令测试进程长期挂起。
      if (!next) controller.abort();
      return typeof next === "function" ? next(request) : next;
    },
  });
  const completed = followReservation({
    id, api, signal: controller.signal,
    onChange: (value) => changes.push(value),
    onError: (message) => errors.push(message),
    ...options,
  });
  return { calls, changes, errors, controller, completed };
}

test("先查询本人订单，再用请求头订阅。忽略心跳、他人事件与重复版本，成功表示已建单", async () => {
  const { calls, changes, errors, completed } = run([
    snapshot("PROCESSING", 0),
    events([
      ":heartbeat", "",
      "event:other", "data:ignored", "",
      "event:reservation", "data:" + status("FAILED", 9, other), "",
      "event:reservation", "data:" + status("PROCESSING", 0), "",
      "event:reservation", "data:{\"reason\":\"核对中\",",
      "data:" + status("REVIEW", 2).slice(1), "",
      "event:reservation", "data:" + status("PROCESSING", 1), "",
      "event:reservation", "data:" + status("SUCCESS", 3), "", "",
    ].join("\r\n")),
  ]);
  await completed;
  assert.deepEqual(calls.map((call) => call.url), [path, path + "/events"]);
  assert.ok(calls.every(({ request }) => request.headers.authorization === "owner-session"));
  assert.equal(calls[1].request.headers.Accept, "text/event-stream");
  assert.equal(calls[0].request.cache, "no-store");
  assert.deepEqual(errors, []);
  assert.deepEqual(changes.map((item) => item.state), ["PROCESSING", "REVIEW", "SUCCESS"]);
  assert.equal(changes[1].reason, "核对中");
  assert.equal(changes[2].order_id, id);
  assert.match(reservationMessages.SUCCESS, /订单已生成/);
  assert.doesNotMatch(reservationMessages.SUCCESS, /已支付|已付款/);
  // 已完成的页面即使在刷新时收到过期的处理中快照也不得回退。
  assert.equal(isNewReservation(id, changes[2], changes[0]), false);
});

test("断线时主动补查，重新订阅后收到失败，页面不重复抢购", async () => {
  const { calls, changes, completed } = run([
    snapshot("PROCESSING", 0),
    events(":heartbeat\n\n"),
    snapshot("PROCESSING", 1),
    events("event: reservation\ndata: " + status("FAILED", 2) + "\n\n"),
  ], { retryMs: 0 });
  await completed;
  assert.deepEqual(calls.map(({ url }) => url), [path, path + "/events", path, path + "/events"]);
  assert.ok(calls.every(({ request }) => request.method === "GET"));
  assert.deepEqual(changes.map((item) => item.version), [0, 1, 2]);
  assert.equal(changes[2].state, "FAILED");
});

// 模拟服务器已接受 SSE 请求，却始终没有返回有效事件。fetch 的终止信号
// 会中止浏览器对正文的读取，测试替身也需要保留这个行为。
function stall({ signal }) {
  const body = new ReadableStream({
    start(controller) {
      signal.addEventListener("abort", () => controller.error(signal.reason), { once: true });
    },
  });
  return new Response(body, { headers: { "Content-Type": "text/event-stream" } });
}

test("长连接超时后补查成功即停止，无须继续订阅", async () => {
  const { calls, changes, completed } = run([
    snapshot("PROCESSING", 0), stall, snapshot("SUCCESS", 1),
  ], { streamTimeout: 10 });
  await completed;
  assert.equal(calls[1].request.signal.aborted, true);
  assert.deepEqual(calls.map(({ url }) => url), [path, path + "/events", path]);
  assert.equal(changes.at(-1).state, "SUCCESS");
});

test("离开页面终止读取，不再补查或显示断网错误", async () => {
  const tracker = run([snapshot("PROCESSING", 0), (request) => {
    setImmediate(() => tracker.controller.abort());
    return stall(request);
  }]);
  await tracker.completed;
  assert.equal(tracker.calls.length, 2);
  assert.equal(tracker.calls[1].request.signal.aborted, true);
  assert.deepEqual(tracker.errors, []);
});

test("查询不到本人订单时不建连，订阅被明确拒绝时也不反复重试", async () => {
  for (const replies of [
    [new Response('{"success":false,"errorMsg":"请求不存在"}')],
    [snapshot("PROCESSING", 0), new Response("", { status: 404 })],
  ]) {
    const expected = replies.length;
    const tracker = run(replies);
    await tracker.completed;
    assert.equal(tracker.calls.length, expected);
    assert.equal(tracker.errors.length, 1);
  }
});

test("鉴权暂时不可用时先退避，恢复后只读原请求，不重复抢购", async () => {
  const outage = () => new Response("", { status: 503, headers: { "X-CityLens-Auth": "unavailable" } });
  const pending = run([snapshot("PROCESSING", 0), outage()], { retryMs: 30000 });
  await new Promise(resolve => setImmediate(resolve));
  pending.controller.abort();
  await pending.completed;
  assert.deepEqual(pending.calls.map(({ url }) => url), [path, path + "/events"]);

  const recovered = run([outage(), snapshot("PROCESSING", 0), outage(), snapshot("SUCCESS", 1)],
    { retryMs: 0 });
  await recovered.completed;
  assert.match(recovered.errors[0], /登录服务暂时不可用/);
  assert.deepEqual(recovered.calls.map(({ url }) => url), [path, path, path + "/events", path]);
  assert.ok(recovered.calls.every(({ request }) => request.method === "GET"));
  assert.deepEqual(recovered.changes.map(({ state }) => state), ["PROCESSING", "SUCCESS"]);
});

test("换号后旧抢券订阅的事件不更新订单，也不再使用新令牌重连", async () => {
  let sameUser = true;
  const result = run([snapshot("PROCESSING", 0), () => {
    sameUser = false;
    return events("event:reservation\ndata:" + status("SUCCESS", 1) + "\n\n");
  }], { active: () => sameUser, retryMs: 0 });
  await result.completed;
  assert.equal(result.calls.length, 2);
  assert.deepEqual(result.changes.map(({ state }) => state), ["PROCESSING"]);
});
