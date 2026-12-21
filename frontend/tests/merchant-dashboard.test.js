import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { createApi } from "../scripts/api.js";
import { MerchantDashboard, shanghaiToday, validRange } from "../scripts/merchant-dashboard.js";

// 渲染项目原有的 Vue 模板并走真实请求封装，外部接口只提供本地固定样本。
// 对照同一窗口的整段汇总与逐日数据，特意让访客去重数和每天的比率不同。
const read = (name) => readFileSync(new URL("../" + name, import.meta.url), "utf8");
const context = {
  clearInterval, setInterval,
  document: { createElement: () => ({ set innerHTML(text) { this.textContent = text; } }) },
};
runInNewContext(read("vendor/vue.js"), context);
const { Vue } = context;
const View = Vue.extend({ ...MerchantDashboard, ...Vue.compile(MerchantDashboard.template) });
const longId = "8338782332456123001";
const shops = '[{"id":' + longId + ',"name":"第一家店"},{"id":2,"name":"第二家店"}]';
const summary = {
  pv: 18, logged_uv: 4, anonymous_uv: 3, likes: 6, comments: 5, claims: 2,
  orders: 4, payments: 2, uses: 1, refunds: 1, mock_payments: 1, sandbox_payments: 1, free_claims: 1,
  visit_order_rate: 0.75, claim_order_rate: 0.5, payment_rate: 0.5, use_rate: 0,
};
const report = {
  status: "READY", as_of_ms: Date.parse("2024-05-03T01:00:00Z"),
  latest_event_ms: Date.parse("2024-05-02T15:58:00Z"), pending: 0,
  summary, trend: [
    { date: "2024-05-01", pv: 6, logged_uv: 3, payment_rate: 0, use_rate: null },
    { date: "2024-05-02", pv: 12, logged_uv: 3, payment_rate: 0.25, use_rate: 0 },
  ],
};

function fixture(t, reply, permissions = () => '{"success":true,"data":' + shops + '}') {
  const calls = [];
  const api = createApi({
    tokenProvider: () => "merchant-token",
    onUnauthorized() {},
    async fetchImpl(url, options) {
      calls.push({ url, ...options });
      const result = url.endsWith("/merchant/shops") ? await permissions() : await reply(url);
      return new Response(typeof result === "string" ? result : JSON.stringify(result));
    },
  });
  const view = new View({ propsData: { api } });
  t.after(() => view.$destroy());
  return { view, calls };
}

function tree(node) {
  return [node, ...(node.children || []).flatMap(tree)];
}

function visible(view) {
  return tree(view._render()).map((node) => node.text).join("").replace(/\s+/g, " ").trim();
}

test("日期按上海自然日切分，允许首尾同日和整 31 天，拒绝越界、无效日期及未来窗口", () => {
  assert.equal(shanghaiToday(Date.parse("2024-02-29T15:59:59Z")), "2024-02-29");
  assert.equal(shanghaiToday(Date.parse("2024-02-29T16:00:00Z")), "2024-03-01");
  const today = "2024-03-31";
  assert.ok(validRange(today, today, today));
  assert.ok(validRange("2024-03-01", today, today));
  for (const [from, to] of [
    ["2024-02-29", today], ["2024-02-30", "2024-03-01"], ["2024-03-02", "2024-03-01"],
    ["", today], [today, "2024-04-01"],
  ]) assert.equal(validRange(from, to, today), false);
});

test("本人主页仅展示授权店铺入口，普通账号不会请求看板，名单失败可重试", async (t) => {
  const html = read("index.html");
  const page = Vue.compile(html.slice(html.indexOf('<div id="app"'), html.indexOf("</body>")).trim());
  assert.match(page.render.toString(), /merchant-dashboard/);
  let failure = true;
  const { view, calls } = fixture(t, () => assert.fail("无授权不能请求经营数据"), () =>
    failure ? { success: false } : { success: true, data: [{ id: 0 }, { id: "2&shopId=0" }] });
  await view.loadShops();
  assert.match(visible(view), /无法读取授权店铺.*重新查询/);
  failure = false;
  await view.loadShops();
  assert.equal(visible(view), "");
  assert.deepEqual(calls.map((call) => call.url), ["/api/merchant/shops", "/api/merchant/shops"]);
});

test("按原始长编号查询获授权店铺，拦截篡改编号和过长日期，手动刷新使用当前选择", async (t) => {
  const { view, calls } = fixture(t, () => ({ success: true, data: report }));
  await view.loadShops();
  assert.equal(calls.length, 1);
  assert.match(visible(view), /查看经营数据/);
  assert.equal(Date.parse(view.to) - Date.parse(view.from), 6 * 86400000);
  view.from = "2024-05-01";
  view.to = "2024-05-02";
  await view.toggle();
  assert.equal(calls[1].url, "/api/merchant/dashboard?shopId=" + longId + "&from=2024-05-01&to=2024-05-02");
  assert.ok(calls.every((call) => call.headers.authorization === "merchant-token" && call.cache === "no-store"));
  view.shopId = "3";
  await view.refresh();
  assert.equal(view.report, null);
  assert.match(visible(view), /请选择本人获授权的店铺/);
  view.shopId = "2";
  view.to = "2024-06-01";
  await view.refresh();
  assert.equal(calls.length, 2);
  assert.match(visible(view), /连续 1 至 31 天/);
  view.to = "2024-05-31";
  await view.refresh();
  assert.equal(calls[2].url, "/api/merchant/dashboard?shopId=2&from=2024-05-01&to=2024-05-31");
});

test("汇总保留区间去重数、渠道标识和转化分母，切换趋势能区分零转化与无样本", async (t) => {
  const { view } = fixture(t, () => ({ success: true, data: report }));
  await view.loadShops();
  await view.toggle();
  const output = visible(view);
  assert.match(output, /登录访客\s*4.*模拟付款.*沙箱付款.*免费券建单/);
  assert.match(output, /访问下单率.*75\.0%.*登录访客数.*预约建单率.*秒杀预约次数/);
  assert.match(output, /付款率.*50\.0%.*可追踪的新订单数.*付款后核销率.*本批已付款单数/);
  assert.equal(view.daily[0].width, "50%");
  assert.equal(view.daily[1].width, "100%");
  // 触发模板实际绑定的指标按钮，确保数值和分母提示随同一种选择更新。
  const trigger = tree(view._render()).find((node) => node.key === "use_rate");
  trigger.data.on.click();
  assert.match(visible(view), /每日趋势 · 付款后核销率.*2024-05-01.*暂无样本.*2024-05-02.*0\.0%/);
  view.selected = view.groups[2][2];
  assert.equal(view.daily[1].width, "25%");
});

test("关闭采集、无数据、部分数据延迟及请求异常不会混为同一状态", async (t) => {
  let result = { success: true, data: { status: "DISABLED", as_of_ms: report.as_of_ms } };
  const { view } = fixture(t, () => result);
  await view.loadShops();
  await view.toggle();
  assert.match(visible(view), /尚未开启行为统计/);
  assert.doesNotMatch(visible(view), /区间汇总/);
  result = { success: true, data: { ...report, status: "EMPTY", latest_event_ms: null } };
  await view.refresh();
  assert.match(visible(view), /所选时间内暂无数据/);
  assert.doesNotMatch(visible(view), /区间汇总/);
  result = { success: true, data: { ...report, status: "PENDING", pending: 5, latest_event_ms: null } };
  await view.refresh();
  assert.match(visible(view), /5 条事件待同步/);
  assert.doesNotMatch(visible(view), /区间汇总/);
  result = { success: true, data: { ...report, status: "PENDING", pending: 2 } };
  await view.refresh();
  assert.match(visible(view), /2 条事件待同步.*区间汇总/);
  result = { success: false, errorMsg: "没有该店铺的查看权限" };
  await view.refresh();
  assert.match(visible(view), /看板读取失败.*重查授权店铺/);
  assert.doesNotMatch(visible(view), /区间汇总/);
});

test("切店、收起或离开页面立即中止请求，旧店的迟到响应不覆盖新店", async (t) => {
  let finish;
  const { view, calls } = fixture(t, (url) => url.includes("shopId=2&")
    ? { success: true, data: report }
    : new Promise((resolve) => { finish = resolve; }));
  await view.loadShops();
  const first = view.toggle();
  view.shopId = "2";
  await view.refresh();
  assert.equal(calls[1].signal.aborted, true);
  finish({ success: true, data: { status: "EMPTY" } });
  await first;
  assert.equal(view.report.status, "READY");
  view.shopId = longId;
  const second = view.refresh();
  view.toggle();
  assert.equal(calls.at(-1).signal.aborted, true);
  finish({ success: true, data: report });
  await second;
  assert.equal(view.report, null);
  const third = view.toggle();
  view.$destroy();
  finish({ success: true, data: report });
  await third;
  assert.equal(calls.at(-1).signal.aborted, true);
  assert.equal(view.report, null);
});
