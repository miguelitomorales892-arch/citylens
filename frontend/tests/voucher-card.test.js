import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { setImmediate } from "node:timers/promises";

// 以和页面相同的 Vue 2 注册全局组件，使用测试时钟触发真正的 watcher 与销毁钩子。
const context = { setInterval, clearInterval };
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), context);
globalThis.Vue = context.Vue;
await import("../scripts/components.js");
delete globalThis.Vue;
const VoucherCard = context.Vue.component("voucher-card");
const timed = {
  id: 9, shopId: 1, type: 1, status: 1, payValue: 1200, stock: 3, orderable: true,
  beginTime: "2026-12-20T12:00:00", endTime: "2026-12-20T13:00:00",
};
const start = Date.parse(timed.beginTime);
const hour = 3600000;

function setup(t, now) {
  t.mock.timers.enable({ apis: ["Date", "setTimeout"], now });
  return (voucher, api) => {
    const view = new VoucherCard({ propsData: { voucher, api } });
    const claims = [];
    view.$on("claim", (item) => claims.push(item));
    t.after(() => view.$destroy());
    return { view, claims };
  };
}

test("普通券区分免费领取与付费购买，拒绝重复提交、下架券及缺失准入标记的券", (t) => {
  const mount = setup(t, start);
  const free = { ...timed, type: 0, payValue: 0 };
  const { view, claims } = mount(free);
  assert.equal(view.label, "立即领取");
  assert.equal(view.period, null);
  view.claim();
  view.busy = true;
  view.claim();
  assert.equal(view.label, "正在提交…");
  assert.deepEqual(claims, [free]);
  assert.equal(mount({ ...free, payValue: 900 }).view.label, "购买优惠券");
  for (const change of [{ status: 2 }, { orderable: false }, { orderable: undefined }]) {
    const denied = mount({ ...free, ...change });
    denied.view.claim();
    assert.equal(denied.view.label, "暂不可领");
    assert.deepEqual(denied.claims, []);
  }
});

test("时段展示精确到开抢和结束时刻，超过截止毫秒后不再发出领取事件", (t) => {
  const { view, claims } = setup(t, start - 1000)(timed);
  assert.equal(view.label, "未开始");
  assert.equal(view.period.text, "2026.12.20 12:00 – 13:00");
  view.claim();
  t.mock.timers.tick(1000);
  assert.equal(view.label, "限时抢购");
  t.mock.timers.tick(hour);
  assert.equal(view.available, true);
  view.claim();
  t.mock.timers.tick(1);
  assert.equal(view.label, "已过期");
  view.claim();
  assert.deepEqual(claims, [timed]);
});

test("售罄与临时关闭分别展示，日期或库存缺失时不能抢购", (t) => {
  const mount = setup(t, start);
  assert.equal(mount({ ...timed, stock: 0, orderable: false }).view.label, "已售罄");
  for (const patch of [
    { stock: null }, { orderable: false }, { orderable: "true" }, { endTime: "bad" },
    { beginTime: timed.endTime }, { beginTime: null },
  ]) {
    const { view, claims } = mount({ ...timed, ...patch });
    assert.equal(view.label, "暂不可领");
    view.claim();
    assert.deepEqual(claims, []);
  }
});

test("同页限时券共享一次服务器时间校准，开抢时重查后仅按最新库存与准入放行", async (t) => {
  const mount = setup(t, start - 1000);
  const paths = [];
  const next = { ...timed, beginTime: "2026-12-20T04:00:00", endTime: "2026-12-20T05:00:00" };
  const api = async (path) => {
    paths.push(path);
    if (path === "/voucher/manage/capabilities") return { data: { server_time: "2026-12-20T03:59:59" } };
    return { data: [{ ...next, shopId: 5 }, { ...next, stock: 2 }] };
  };
  const { view, claims } = mount({ ...next, orderable: false }, api);
  const other = mount({ ...next, id: 10, orderable: false }, api);
  await setImmediate();
  assert.deepEqual(paths, ["/voucher/manage/capabilities"]);
  assert.equal(view.label, "未开始");
  assert.equal(view.period.text, "2026.12.20 12:00 – 13:00");
  other.view.$destroy();
  t.mock.timers.tick(1000);
  assert.equal(view.available, false);
  await setImmediate();
  assert.deepEqual(paths, ["/voucher/manage/capabilities", "/voucher/list/1"]);
  assert.equal(view.available, true);
  assert.deepEqual(claims, []);
  view.claim();
  assert.equal(claims[0].stock, 2);
});

test("校时失败回退到本地时间，开抢时服务端仍未开放或补查失败都不能提交", async (t) => {
  const mount = setup(t, start - 1);
  const cases = [[], [{ ...timed, orderable: false }], null].map((rows) =>
    mount({ ...timed, orderable: false }, async (path) => {
      if (!rows || path !== "/voucher/list/1") throw new Error("无法连接");
      return { data: rows };
    }),
  );
  await setImmediate();
  t.mock.timers.tick(1);
  await setImmediate();
  for (const { view, claims } of cases) {
    assert.equal(view.label, "暂不可领");
    view.claim();
    assert.deepEqual(claims, []);
  }
});

test("更新券和销毁组件会取消补查，迟到的响应与边界计时器不会改变新卡片", async (t) => {
  const mount = setup(t, start - 1);
  let release, signal;
  const api = async (path, options) => {
    if (path === "/voucher/manage/capabilities") return { data: {} };
    signal = options.signal;
    return new Promise((resolve) => { release = resolve; });
  };
  const { view } = mount({ ...timed, orderable: false }, api);
  await setImmediate();
  t.mock.timers.tick(1);
  assert.equal(signal.aborted, false);
  view.voucher = { ...timed, type: 0, id: 99, payValue: 0 };
  await view.$nextTick();
  assert.equal(signal.aborted, true);
  release({ data: [timed] });
  await setImmediate();
  assert.equal(view.item.id, 99);
  const { view: removed } = mount(timed);
  removed.$destroy();
  t.mock.timers.tick(hour + 1);
  assert.equal(removed.now, start);
});

test("远期活动分段计时，后台页面即使定时器尚未执行也会在点击时复核到期状态", (t) => {
  const mount = setup(t, start - 30 * 24 * hour);
  const { view, claims } = mount(timed);
  t.mock.timers.tick(2147483647);
  assert.equal(view.label, "未开始");
  t.mock.timers.tick(30 * 24 * hour - 2147483647);
  assert.equal(view.available, true);
  t.mock.timers.setTime(start + hour + 1);
  view.claim();
  assert.deepEqual(claims, []);
  assert.equal(view.label, "已过期");
});
