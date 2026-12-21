import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { createApi } from "../scripts/api.js";
import { AdminShops, AdminVouchers } from "../scripts/admin-catalog.js";

const context = {
  clearInterval, setInterval,
  document: { createElement: () => ({ set innerHTML(value) { this.textContent = value; } }) },
};
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), context);
const { Vue } = context;
const { ShopDirectory } = AdminShops.components;
const coffee = "/assets/places/coffee.svg";
const shop = {
  id: "8673265338015547409", name: "窗口咖啡", typeId: 5, address: "水边 8 号", images: coffee,
  x: 120.21, y: 30.23, score: 48, comments: 24, sold: 60, avgPrice: 25,
};
const caps = {
  can_create_voucher: true, server_time: "2026-12-21T16:00:00.123456789", server_zone: "Asia/Shanghai",
};
const ordinary = { title: "手冲券", rules: "仅周一可用", payValue: "19.99", actualValue: "29.90" };
const flash = { ...ordinary, flash: true, stock: "16", beginTime: "2026-12-21T16:30", endTime: "2026-12-21T17:30" };
const ok = (data) => ({ success: true, data });

function fixture(t, component, reply, props = {}) {
  const requests = [];
  const api = createApi({
    tokenProvider: () => "admin-session", onUnauthorized() {},
    async fetchImpl(url, { method, body, signal, headers }) {
      requests.push({ url, method, body: body ? JSON.parse(body) : null, signal, headers });
      const result = await reply(requests.length);
      return new Response(typeof result === "string" ? result : JSON.stringify(result));
    },
  });
  const Component = Vue.extend({ ...component, ...Vue.compile(component.template) });
  const view = new Component({ propsData: { ...props, api } });
  t.after(() => view.$destroy());
  return { view, requests };
}

function visible(view) {
  const flatten = (item) => [item.text, ...(item.children || []).map(flatten)].join("");
  return flatten(view._render()).replace(/\s+/g, " ");
}

async function vouchers(t, reply) {
  const result = fixture(t, AdminVouchers, (n) =>
    [ok(caps), ok([shop]), ok([])][n - 1] || reply(n - 3), { shopId: shop.id });
  await result.view.initialize();
  result.view.compose();
  return result;
}

test("门店检索翻页沿用已提交条件，旧请求迟到不能覆盖新结果", async (t) => {
  let unblock;
  const { view, requests } = fixture(t, ShopDirectory, (n) => {
    if (n === 1) return ok([{ id: 5, name: "咖啡" }]);
    if (n === 2) return new Promise((resolve) => { unblock = resolve; });
    return { ...ok([shop]), total: 20 };
  });
  await view.loadTypes();
  const stale = view.search();
  view.keyword = " 窗口 ";
  view.typeId = "5";
  await view.search();
  unblock(ok([]));
  await stale;
  assert.match(visible(view), /窗口咖啡/);
  assert.equal(requests[1].signal.aborted, true);
  view.keyword = "还没提交";
  await view.load(2);
  const url = new URL(requests[3].url, "https://citylens.test");
  assert.equal(url.pathname, "/api/shop/catalog");
  assert.deepEqual(Object.fromEntries(url.searchParams), { keyword: "窗口", typeId: "5", page: "2", size: "8" });
});

test("新增门店只发送白名单字段，按选择顺序保存站内插画，保存后可跳到发券", async (t) => {
  const { view, requests } = fixture(t, AdminShops, () => '{"success":true,"data":8673265338015547409}');
  view.types = [{ id: 5, name: "咖啡" }];
  await view.edit();
  assert.match(visible(view), /新增门店/);
  Object.assign(view.draft, { ...shop, id: undefined, typeId: "5", area: "桥头", openHours: "9:00–21:00" });
  view.chooseCover(coffee);
  view.chooseCover("/assets/places/books.svg");
  await Promise.all([view.save(), view.save()]);
  assert.equal(requests.length, 1);
  assert.equal(requests[0].method, "POST");
  assert.equal(requests[0].url, "/api/shop");
  assert.deepEqual(requests[0].body, {
    name: shop.name, typeId: "5", address: shop.address, area: "桥头", x: 120.21, y: 30.23,
    images: coffee + ",/assets/places/books.svg", avgPrice: 25, openHours: "9:00–21:00",
  });
  assert.match(visible(view), /已保存/);
  let target;
  view.$on("navigate", (value) => { target = value; });
  view.issue(view.saved.id);
  assert.deepEqual(target, { page: "vouchers", shopId: shop.id });
});

test("编辑前用批量接口核对门店，阻止错误坐标、分类、外链、均价与伪造统计", async (t) => {
  const { view, requests } = fixture(t, AdminShops, (n) => n === 1 ? ok([shop]) : ok());
  view.types = [{ id: 5, name: "咖啡" }];
  await view.edit(shop.id);
  assert.equal(requests[0].url, "/api/shop/batch?ids=" + shop.id);
  assert.match(visible(view), /编辑门店/);
  const original = { ...view.draft };
  for (const invalid of [
    { y: "85.06" }, { x: "" }, { x: "181" }, { typeId: "23" }, { covers: [] },
    { covers: ["https://example.invalid/a.jpg"] }, { covers: Array(10).fill(coffee) },
    { avgPrice: "10.5" }, { avgPrice: "1000001" }, { address: " " }, { name: " " },
  ]) {
    view.draft = { ...original, ...invalid };
    await view.save();
    assert.ok(view.error);
    assert.equal(requests.length, 1);
  }
  view.draft = { ...original, name: "小溪咖啡" };
  await view.save();
  assert.equal(requests[1].method, "PUT");
  assert.deepEqual(requests[1].body, { name: "小溪咖啡", id: shop.id });
});

test("只修改营业时间时不回传旧地址、店名或价格", async (t) => {
  const { view, requests } = fixture(t, AdminShops, (n) => n === 1 ? ok([shop]) : ok());
  view.types = [{ id: 5, name: "咖啡" }];
  await view.edit(shop.id);
  await view.save();
  assert.equal(requests.length, 1);
  assert.match(view.error, /未修改/);
  view.draft.openHours = "10:00-18:00";
  await view.save();
  assert.deepEqual(requests[1].body, { id: shop.id, openHours: "10:00-18:00" });
  assert.match(visible(view), /已保存.*窗口咖啡/);
});

test("发券权限须为布尔真，拒绝时不请求门店和券列表", async (t) => {
  for (const flag of [false, "true", 1, undefined]) {
    const { view, requests } = fixture(t, AdminVouchers, () => ok({ ...caps, can_create_voucher: flag }), { shopId: "1" });
    await view.initialize();
    view.compose();
    assert.equal(view.draft, null);
    assert.match(visible(view), /没有发券权限/);
    assert.equal(requests.length, 1);
    assert.equal(requests[0].url, "/api/voucher/manage/capabilities");
  }
});

test("先核对门店和券信息，确认后创建普通券，金额用整数分，不携带限时字段", async (t) => {
  const { view, requests } = await vouchers(t, (n) =>
    n === 1 ? ok(32) : ok([{ id: 32, shopId: shop.id, title: "手冲券", orderable: true, type: 0 }]));
  Object.assign(view.draft, flash, { flash: false });
  view.preview();
  assert.match(visible(view), /确认发券信息.*手冲券/);
  assert.equal(requests.length, 3);
  await Promise.all([view.issue(), view.issue()]);
  assert.equal(requests[3].method, "POST");
  assert.equal(requests[3].url, "/api/voucher");
  assert.equal(requests[3].headers.authorization, "admin-session");
  assert.deepEqual(requests[3].body, { ...ordinary, payValue: 1999, actualValue: 2990, subTitle: "", shopId: shop.id });
  assert.equal(requests[4].url, "/api/voucher/list/" + shop.id);
  assert.equal(requests.length, 5);
  assert.match(visible(view), /已创建/);
});

test("限时券按服务端时区提交本地时间，免费券允许零售价，支持库存跳转", async (t) => {
  const { view, requests } = await vouchers(t, (n) => n === 1 ? ok(34) : ok([]));
  Object.assign(view.draft, flash, { payValue: "0.00" });
  view.preview();
  assert.match(visible(view), /限时券.*Asia\/Shanghai/);
  await view.issue();
  assert.equal(requests[3].url, "/api/voucher/seckill");
  assert.deepEqual(requests[3].body, {
    ...ordinary, payValue: 0, actualValue: 2990, subTitle: "", shopId: shop.id, stock: 16,
    beginTime: flash.beginTime + ":00", endTime: flash.endTime + ":00",
  });
  let target;
  view.$on("navigate", (value) => { target = value; });
  view.inventory(view.created.id);
  assert.deepEqual(target, { page: "inventory", voucherId: "34" });
});

test("非法金额、库存或活动时段不能进入确认流程，切换店铺不能提交旧券", async (t) => {
  const { view, requests } = await vouchers(t, () => ok([]));
  for (const changes of [
    { payValue: "1.239" }, { payValue: "3e1" }, { payValue: "-1" }, { payValue: "" },
    { actualValue: "19" }, { actualValue: "0" }, { actualValue: "100000.01" },
    { stock: "0" }, { stock: "100001" }, { stock: "1.1" }, { beginTime: "2026-02-30T00:10" },
    { endTime: flash.beginTime }, { beginTime: "2026-01-01T00:00", endTime: "2026-02-01T00:00" },
    { rules: " " }, { title: "长".repeat(97) },
  ]) {
    Object.assign(view.draft, flash, changes);
    view.preview();
    assert.equal(view.review, null);
    assert.ok(view.error);
  }
  Object.assign(view.draft, flash);
  view.preview();
  view.shop = { ...shop, id: 12 };
  await view.issue();
  assert.equal(requests.length, 3);
});

test("提交结果未知时阻止重复发券，切回列表只补查原门店", async (t) => {
  const { view, requests } = await vouchers(t, (n) => {
    if (n === 1) throw new Error("offline");
    return ok([]);
  });
  Object.assign(view.draft, ordinary);
  view.preview();
  await view.issue();
  assert.match(visible(view), /避免重复发券/);
  await view.issue();
  assert.equal(requests.length, 4);
  view.close();
  assert.equal(requests.length, 5);
  assert.equal(requests[4].method, "GET");
});
