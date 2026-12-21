import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { AdminOps } from "../scripts/admin-ops.js";
import { createApi } from "../scripts/api.js";

const context = {
  clearInterval, setInterval,
  document: { createElement: () => ({ set innerHTML(text) { this.textContent = text; } }) },
};
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), context);
const View = context.Vue.extend({ ...AdminOps, ...context.Vue.compile(AdminOps.template) });
const id = "9223372036854775790";
const ok = (data, total) => ({ success: true, data, total });
const inventory = {
  voucher_id: id, database_consistent: true, unresolved_reservations: 0,
  initial_stock: 5, database_remaining: 4, redis_remaining: "4", redis_difference: 0,
  persisted_orders: 1, released_orders: 0,
};

function fixture(t, section, ...replies) {
  const requests = [];
  const api = createApi({
    tokenProvider: () => "session",
    onUnauthorized() {},
    async fetchImpl(url, { method, headers, body, signal }) {
      const { pathname, searchParams } = new URL(url, "https://citylens.test");
      requests.push({ path: method + " " + pathname, params: Object.fromEntries(searchParams), headers, body, signal });
      const reply = await replies.shift();
      if (reply instanceof Response) return reply;
      // 模拟服务端直接使用数字返回 Java Long，避免测试只覆盖已转换的字符串。
      return new Response(JSON.stringify(reply).replaceAll(JSON.stringify(id), id));
    },
  });
  const view = new View({ propsData: { api, section } });
  t.after(() => view.$destroy());
  return { view, requests };
}

function visible(view) {
  function walk(node) {
    return node.text || (node.children || []).map(walk).join(" ");
  }
  return walk(view._render()).replace(/\s+/g, " ");
}

test("运营统计区分全站与门店，上海日界线与访客窗口分别校验，关闭采集时提示", async (t) => {
  const { view, requests } = fixture(t, "analytics",
    ok({ pv: 11, analytics_enabled: false }), ok({ pv: 7, payment_rate: 0 }),
    ok({ pv: 3, anonymous_uv: 1, logged_uv: 2, relative_error: 0.05, estimate_available: true }));
  view.from = "2024-02-01";
  view.to = "2024-02-30";
  await view.loadStats();
  assert.equal(requests.length, 0);
  view.to = "2024-02-29";
  await view.loadStats();
  assert.equal(requests.length, 1);
  assert.equal(requests[0].path, "GET /api/ops/activity");
  assert.deepEqual(requests[0].params, { shopId: "0", from: view.from, to: view.to });
  assert.match(visible(view), /未开启行为采集/);
  assert.match(visible(view), /无样本/);
  view.shop = id;
  view.days = 2;
  await view.loadStats();
  assert.equal(requests.length, 1);
  view.days = 7;
  await view.loadStats();
  assert.equal(requests[1].params.shopId, id);
  assert.equal(requests[2].path, "GET /api/ops/visitors");
  assert.deepEqual(requests[2].params, { shopId: id, end: view.to, days: "7" });
  assert.match(visible(view), /订单付款率 0.0%/);
  assert.match(visible(view), /相对误差 5.0%/);
});

test("访客服务失败时保留正常的活动统计", async (t) => {
  const { view } = fixture(t, "analytics", ok({ pv: 6 }), new Response("", { status: 503 }));
  view.shop = "1";
  await view.loadStats();
  assert.equal(view.activity.pv, 6);
  assert.ok(view.visitorError);
  assert.equal(view.visitors, null);
});

test("库存需先核对相同券编号。取消不提交，发布及恢复均需确认并重新核对", async (t) => {
  const { view, requests } = fixture(t, "inventory", ok({ ...inventory, redis_remaining: null, redis_difference: null }),
    ok(), ok(inventory), ok(), ok({ ...inventory, unresolved_reservations: 1 }));
  view.ask("publish");
  for (const bad of ["", "-1", "1/2", "9223372036854775808"]) {
    view.voucher = bad;
    await view.reconcile();
  }
  assert.equal(view.pending, null);
  assert.equal(requests.length, 0);
  view.voucher = id;
  await view.reconcile();
  assert.match(visible(view), /Redis 库存缺失/);
  assert.equal(requests[0].path, "GET /api/ops/seckill/" + id + "/reconcile");
  view.voucher = "2";
  view.ask("recover");
  assert.equal(view.pending, null);
  view.voucher = id;
  view.ask("recover");
  assert.match(visible(view), /暂停抢购/);
  assert.ok(view.pending.target.includes(id));
  view.cancel();
  await view.confirmAction();
  assert.equal(requests.length, 1);
  for (const action of ["publish", "recover"]) {
    view.ask(action);
    await Promise.all([view.confirmAction(), view.confirmAction()]);
    assert.equal(requests.at(-2).path, "POST /api/ops/seckill/" + id + "/" + action);
    assert.equal(requests.at(-1).path, requests[0].path);
  }
  view.ask("recover");
  assert.equal(view.pending, null);
  assert.equal(requests.length, 5);
});

test("只处理当前队列中的待核对与失败请求，不暴露死信载荷和异常文本", async (t) => {
  const review = { order_id: id, voucher_id: 7, state: "REVIEW", attempts: 3 };
  const failed = { ...review, state: "FAILED" };
  const { view, requests } = fixture(t, "inventory", ok([review]), ok(), ok([review]),
    ok(), ok([failed]), ok(), ok([]), ok([{ order_id: id, message_id: "142-0", payload: "private", reason: "secret" }]));
  await view.loadQueue();
  assert.equal(requests[0].path, "GET /api/ops/seckill/tasks");
  const stale = view.rows[0];
  view.ask("retry", { ...review });
  assert.equal(view.pending, null);
  for (const action of ["retry", "fail", "compensate"]) {
    const row = view.rows[0];
    if (action === "compensate") {
      view.ask("retry", row);
      assert.equal(view.pending, null);
    }
    view.ask(action, row);
    assert.equal(view.pending.id, id);
    assert.ok(view.pending.target.includes("限时券 7"));
    assert.equal(requests.at(-1).path, requests[0].path);
    await view.confirmAction();
    const suffix = action === "retry" ? "retry" : "fail";
    assert.equal(requests.at(-2).path, "POST /api/ops/seckill/requests/" + id + "/" + suffix);
  }
  view.ask("fail", stale);
  assert.equal(view.pending, null);
  await view.loadQueue("dead");
  assert.equal(requests.at(-1).path, "GET /api/ops/seckill/dead-letters");
  assert.match(visible(view), /142-0/);
  assert.doesNotMatch(JSON.stringify(view.rows) + visible(view), /private|secret/);
});

test("业务投递状态和分页正确，支持长事件编号，重试后保留当前页", async (t) => {
  const { view, requests } = fixture(t, "events", ok([{ id, state: "REVIEW", kind: "LIKE", attempts: 5 }], 43),
    ok(), ok([{ id: 9, state: "PENDING" }], 42), ok([{ consumer_group: "test", event_id: 7, payload: "sensitive" }]));
  view.filter = "REVIEW";
  await view.loadQueue("business", 2);
  assert.deepEqual(requests[0].params, { page: "2", size: "20", state: "REVIEW" });
  assert.equal(view.total, 43);
  assert.equal(view.rows[0].id, id);
  view.ask("business", view.rows[0]);
  assert.equal(requests.length, 1);
  await view.confirmAction();
  assert.equal(requests[1].path, "POST /api/ops/outbox/" + id + "/retry");
  assert.equal(requests[1].headers.authorization, "session");
  assert.deepEqual(requests[2].params, requests[0].params);
  view.ask("business", view.rows[0]);
  assert.equal(view.pending, null);
  await view.loadQueue("failures");
  assert.equal(requests[3].path, "GET /api/ops/messages/failures");
  assert.doesNotMatch(visible(view), /sensitive/);
});

test("分析投递仅重试待复核且编号有效的事件，不在业务失败后自动重发", async (t) => {
  const { view, requests } = fixture(t, "events", ok([
    { state: "REVIEW", event_id: "../1" }, { state: "SENT", event_id: "test" },
    { state: "REVIEW", event_id: "LIKE:4:7:12", payload: "private" },
  ]), { success: false, errorMsg: "事件不在待核对状态" }, ok([{ topic: "visit", message_offset: id, reason: "private" }]));
  await view.loadQueue("analytics");
  assert.equal(requests[0].path, "GET /api/ops/analytics/outbox");
  for (const row of view.rows.slice(0, 2)) {
    view.ask("analytics", row);
    assert.equal(view.pending, null);
  }
  view.ask("analytics", view.rows[2]);
  await view.confirmAction();
  assert.equal(requests[1].path, "POST /api/ops/analytics/outbox/LIKE:4:7:12/retry");
  assert.equal(view.error, "事件不在待核对状态");
  assert.equal(requests.length, 2);
  assert.equal(view.rows.length, 0);
  await view.loadQueue("analyticsFailures");
  assert.equal(requests.at(-1).path, "GET /api/ops/analytics/failures");
  assert.doesNotMatch(visible(view), /private/);
});

const batch = {
  checked: 4, differences: 1, repaired: 0, next: id,
  details: [{ target_id: 12, before: "1", expected: "3", after: "1", state: "DIFFERENCE" }],
};

test("检查采用原始长游标，修复确认明确显示范围且沿用已读参数，不能再次提交旧结果", async (t) => {
  const { view, requests } = fixture(t, "consistency", ok(batch), ok(batch),
    ok({ ...batch, repaired: 1, details: [{ ...batch.details[0], after: "3", state: "REPAIRED" }] }));
  view.kind = "BLOG";
  view.limit = "201";
  await view.inspect();
  view.limit = "4";
  view.after = "-1";
  await view.inspect();
  view.after = "0";
  view.ask("repair");
  assert.equal(view.pending, null);
  assert.equal(requests.length, 0);
  await view.inspect();
  assert.equal(requests[0].path, "GET /api/ops/consistency");
  await view.nextBatch();
  assert.deepEqual(requests[1].params, { kind: "BLOG", after: id, limit: "4" });
  view.ask("repair");
  assert.match(visible(view), /最多 4 条/);
  view.limit = "200";
  await view.confirmAction();
  assert.equal(requests[2].path, "POST /api/ops/consistency");
  assert.deepEqual(requests[2].params, requests[1].params);
  assert.match(visible(view), /已修复 1 处/);
  view.ask("repair");
  assert.equal(view.pending, null);
});

test("消息未读仅人工核对，未发现差异的其他检查也无修复入口", async (t) => {
  const { view } = fixture(t, "consistency", ok(batch), ok({ ...batch, details: [], differences: 0 }));
  view.kind = "INBOX";
  await view.inspect();
  view.ask("repair");
  assert.equal(view.pending, null);
  assert.doesNotMatch(visible(view), /修复本批/);
  view.kind = "BLOG";
  await view.inspect();
  view.ask("repair");
  assert.equal(view.pending, null);
});

test("组件卸载取消在途查询，旧会话不能重新显示数据", async (t) => {
  let finish;
  const { view, requests } = fixture(t, "events", new Promise(resolve => { finish = resolve; }));
  const request = view.loadQueue();
  view.$destroy();
  assert.equal(requests[0].signal.aborted, true);
  finish(ok([{ id: 1, state: "REVIEW" }]));
  await request;
  assert.equal(view.loaded, false);
});
