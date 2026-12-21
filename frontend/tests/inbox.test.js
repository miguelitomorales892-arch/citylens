import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { createApi } from "../scripts/api.js";
import { InboxPage, InboxOrder, inboxLink, unreadCount } from "../scripts/inbox.js";

// 仅模拟 HTTP 响应，保留项目实际的授权头、查询参数和长整数解析。
const context = { clearInterval, setInterval };
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), context);
const Inbox = context.Vue.extend(InboxPage);
const id = (index = 0) => String(7331500000000000000n - BigInt(index));
function item(index = 0, kind = "LIKE", extra = {}) {
  return {
    id: id(index), kind, unread: 1, available: 1, actor_id: id(30), target_id: id(40),
    source_id: id(50), created_at: "2026-12-20T10:00:00", ...extra,
  };
}

function fixture(t, reply) {
  const calls = [];
  const changes = [];
  const api = createApi({
    tokenProvider: () => "current-account",
    onUnauthorized() {},
    async fetchImpl(url, options) {
      calls.push({ url, ...options });
      return new Response(JSON.stringify(await reply(calls.length, url)));
    },
  });
  const view = new Inbox({ propsData: { api, unread: 2 } });
  view.$on("refresh-count", () => changes.push("count"));
  view.$on("visit", (url) => changes.push(url));
  t.after(() => view.$destroy());
  return { view, calls, changes, api };
}

test("消息详情只允许打开本地已知目标，按原始长编号跳转，已失效或错误目标不生成链接", () => {
  const expected = {
    LIKE: "/blog-detail.html?id=" + id(40),
    FOLLOW: "/other-info.html?id=" + id(40),
    COMMENT: "/blog-detail.html?id=" + id(40) + "&comment=" + id(50) + "#comment-heading",
    REPLY: "/blog-detail.html?id=" + id(40) + "&comment=" + id(50) + "#comment-heading",
    SECKILL: "/orders.html?order=" + id(40),
    FAILED: "/orders.html?request=" + id(40),
    REFUND: "/orders.html?order=" + id(40),
  };
  for (const [kind, url] of Object.entries(expected)) {
    assert.equal(inboxLink(item(0, kind)), url);
    assert.equal(inboxLink(item(0, kind, { available: 0 })), "");
    assert.equal(inboxLink(item(0, kind, { target_id: "../other" })), "");
  }
  assert.equal(inboxLink(item(0, "REPLY", { source_id: Number(id(40)) })), "");
  assert.equal(inboxLink(item(0, "OTHER")), "");
});

test("首次读取全部消息，下一页使用第 20 条原始编号，分类切换后从最新开始", async (t) => {
  const page = Array.from({ length: 20 }, (_, i) => item(i));
  const { view, calls } = fixture(t, (n) => ({
    success: true, data: [page, [item(20)], [item(21, "REPLY")]][n - 1],
  }));
  await Promise.all([view.load(), view.load()]);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, "/api/inbox?before=0");
  assert.equal(calls[0].headers.authorization, "current-account");
  await view.load();
  assert.equal(calls[1].url, "/api/inbox?before=" + id(19));
  assert.equal(view.rows.length, 21);
  assert.equal(view.more, false);
  await view.filter("REPLY");
  assert.equal(calls[2].url, "/api/inbox?kind=REPLY&before=0");
  assert.equal(view.rows.length, 1);
  assert.equal(view.rows[0].id, id(21));
});

test("已读仅在提交成功后更新，再查全局未读数。重复标记、已失效详情和失败请求不误跳转", async (t) => {
  const { view, calls, changes } = fixture(t, (n) => {
    if (n === 1) return { success: true, data: [item(), item(1, "COMMENT", { available: 0 })] };
    return { success: n !== 2, errorMsg: "标记失败" };
  });
  await view.load();
  const [row, deleted] = view.rows;
  await view.read(row, true);
  assert.equal(row.unread, 1);
  assert.ok(row.error);
  assert.deepEqual(changes, []);
  await Promise.all([view.read(row, true), view.read(row, true)]);
  await view.read(row);
  assert.equal(calls.length, 3);
  assert.equal(calls[2].url, "/api/inbox/" + id() + "/read");
  assert.equal(calls[2].method, "PUT");
  assert.equal(calls[2].body, undefined);
  assert.equal(row.unread, 0);
  assert.deepEqual(changes, ["count", inboxLink(row)]);
  await view.read(deleted);
  assert.equal(deleted.unread, 0);
  assert.deepEqual(changes, ["count", inboxLink(row), "count"]);
});

test("未读总数来自独立接口，读取异常不能被当成零条未读", async (t) => {
  const { api, calls } = fixture(t, (n) => ({ success: n !== 4, data: [67, 0, -1][n - 1] }));
  for (const expected of [67, 0, null, null]) {
    assert.equal(await unreadCount(api, new AbortController().signal), expected);
  }
  assert.ok(calls.every((call) => call.url === "/api/inbox/unread"));
});

test("切换分类或离开页面时终止旧请求，迟到响应不能写回下一分类", async (t) => {
  let release;
  const { view, calls } = fixture(t, (n) => n === 2
    ? { success: true, data: [item(1, "FOLLOW")] }
    : new Promise((resolve) => { release = resolve; }));
  const old = view.load();
  await view.filter("FOLLOW");
  assert.ok(calls[0].signal.aborted);
  release({ success: true, data: [item()] });
  await old;
  assert.equal(view.rows[0].kind, "FOLLOW");
  const mark = view.read(view.rows[0]);
  view.$destroy();
  assert.ok(calls[2].signal.aborted);
  release({ success: true });
  await mark;
  assert.equal(view.rows[0].unread, 1);
});

test("关联订单通过本人详情接口单独获取，返回编号不一致时拒绝展示", async (t) => {
  const Detail = context.Vue.extend(InboxOrder);
  for (const orderId of [id(40), id(41)]) {
    const { api, calls } = fixture(t, () => ({
      success: true, data: { id: orderId, voucherTitle: "下午茶", status: 6, payValue: 1200 },
    }));
    const panel = new Detail({ propsData: { id: id(40), api } });
    t.after(() => panel.$destroy());
    await panel.load();
    assert.equal(calls[0].url, "/api/voucher-order/" + id(40));
    assert.equal(panel.error, orderId !== id(40));
    if (panel.error) assert.equal(panel.detail, null);
    else assert.equal(panel.detail.order_id, id(40));
  }
});

test("列表加载失败保留已读页和原游标，重试时去除重复通知", async (t) => {
  const first = Array.from({ length: 20 }, (_, index) => item(index));
  const { view, calls } = fixture(t, (n) => ({
    success: n !== 2, data: n === 1 ? first : [item(19), item(20)],
  }));
  await view.load();
  await view.load();
  assert.ok(view.error);
  assert.equal(view.rows.length, 20);
  await view.load();
  assert.equal(view.rows.length, 21);
  assert.equal(calls[1].url, calls[2].url);
});

test("推送与旧分页并发时按消息号合并，重放不恢复未读，分类不符不混入当前列表", async (t) => {
  const page = Array.from({ length: 20 }, (_, i) => item(i));
  const { view, calls } = fixture(t, (n) => ({
    success: true, data: [page, [item(20)], []][n - 1],
  }));
  const loading = view.load();
  view.receive(item(-2));
  view.receive(item(-1));
  view.receive(item(0, "LIKE", { unread: 0 }));
  await loading;
  view.receive(item(0));
  assert.equal(view.rows.length, 22);
  assert.deepEqual(Array.from(view.rows.slice(0, 3), (row) => row.id), [id(-2), id(-1), id(0)]);
  assert.equal(view.rows[2].unread, 0);
  await view.load();
  assert.equal(calls[1].url, "/api/inbox?before=" + id(19));
  await view.filter("FOLLOW");
  view.receive(item(-3, "LIKE"));
  view.receive(item(-4, "FOLLOW"));
  assert.equal(view.rows.length, 1);
  assert.equal(view.rows[0].kind, "FOLLOW");
});

test("首屏先返回而首连起点更新时补查一次，避免遗漏请求之间的新消息", async (t) => {
  const { view, calls } = fixture(t, (n) => ({
    success: true, data: n === 1 ? [item(1)] : [item(0), item(1)],
  }));
  await view.load();
  await view.checkStart(id(0));
  assert.equal(view.rows[0].id, id(0));
  await view.checkStart(id(0));
  assert.equal(calls.length, 2);
});
