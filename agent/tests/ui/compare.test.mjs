import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { frontend, start } from "./guide-fixture.mjs";

const { readShops } = await import(pathToFileURL(resolve(frontend, "scripts/agent/shops.js")));
const page = {
  version: 3, listVersion: "a".repeat(32), status: "ok", page: 2, hasMore: true, comparisonEnabled: true,
  filters: { category: "美食", maxPrice: 80 }, selectedShopId: "22",
  cards: [
    { shopId: "11", name: "甲店", scoreTenths: 46, avgPriceYuan: 60, x: 120.1, y: 30.2 },
    { shopId: "22", name: "乙店" },
    { shopId: "33", name: "丙店", hours: "按登记时段推算" },
  ],
};

function comparison() {
  return { ...page, comparison: {
    summary: "第一家人均 60 元，第三家人均未知。", people: 2, billCents: 12500,
    notes: { snapshotVersion: "s6", indexVersion: "i6", date: "2026-10-09", planned: 2,
      checked: 2, eligible: 2, scope: "prefer", method: "keyword", degraded: false },
    rows: [
      { ordinal: 3, shopId: "33", discount: "未核实规则",
        evidence: [{ feature: "quiet", period: "晚餐", verdict: "unknown", citations: [] }] },
      { ordinal: 1, shopId: "11", estimatedCents: 12000,
        offer: { id: "9007199254740997", shopId: "11", title: "全单券", payCents: 8900, faceCents: 10000,
          kind: "ordinary", asOf: "2026-10-09T02:01:00Z", admission: "open", applicability: "yes",
          ownership: "unchecked", rulesVersion: "1", topUpCents: 2500, spendCents: 11400 },
        evidence: [{ feature: "quiet", period: "晚餐", verdict: "conflict", citations: [
          { noteId: "31", shopId: "11", segment: 0, version: "2", text: "轻声交谈", level: "for", period: "工作日晚餐" },
          { noteId: "32", shopId: "11", segment: 1, version: "3", text: "有些吵", level: "against", period: "工作日晚餐" },
        ] }] },
    ],
  } };
}

async function present(t, data = page) {
  const browser = await start(t, { message: "美食" });
  browser.requests[0].finish(data);
  await setImmediate();
  assert.equal(browser.vm.view, data.status);
  return browser;
}

function locate(t, getCurrentPosition) {
  const descriptor = Object.getOwnPropertyDescriptor(globalThis, "navigator");
  Object.defineProperty(globalThis, "navigator", { configurable: true, value: { geolocation: { getCurrentPosition } } });
  t.after(() => {
    if (descriptor) Object.defineProperty(globalThis, "navigator", descriptor);
    else delete globalThis.navigator;
  });
}

test("增量笔记和快照分开标记，同一编号切换来源或版本须重新复核", () => {
  const data = comparison();
  const prior = readShops(data).comparison;
  assert.equal(prior.notes.delta, false);
  const quote = result => result.rows[1].evidence[0].quotes[0];
  Object.assign(data.comparison.notes, { snapshotVersion: "delta14", indexVersion: "i14" });
  const delta = readShops(data).comparison;
  assert.equal(delta.notes.delta, true);
  assert.notEqual(quote(prior).key, quote(delta).key);
  data.comparison.rows[1].evidence[0].citations[0].version = "105";
  assert.notEqual(quote(readShops(data).comparison).key, quote(delta).key);
});

test("未启用、旧响应或单店名单不提供对比入口，保留单店和地图", () => {
  for (const enabled of [false, undefined, "true"]) {
    const shops = readShops({ ...comparison(), comparisonEnabled: enabled });
    assert.equal(shops.comparisonEnabled, false);
    assert.equal(shops.comparison, null);
    assert.equal(shops.rows[0].mapped, true);
    assert.equal(shops.selected, "22");
  }
  assert.equal(readShops({ ...page, cards: [page.cards[1]] }).comparisonEnabled, false);
});

test("按勾选顺序指定两家，未授权不取坐标，仅提交一次，不发店号和私有动作", async t => {
  let reads = 0;
  locate(t, () => { reads++; });
  const { vm, requests } = await present(t);
  const choice = { source: vm.shops, picks: [3, 1] };
  vm.compare(choice);
  vm.compare(choice);
  assert.equal(reads, 0);
  assert.equal(requests.length, 2);
  const { clientTurnId, ...fields } = requests[1].body;
  assert.notEqual(clientTurnId, requests[0].body.clientTurnId);
  assert.deepEqual(fields, { message: "对比第3家和第1家", sessionId: "session-1",
    expectedVersion: 3, listVersion: page.listVersion });
  requests[1].finish({ ...comparison(), version: 4 });
  await setImmediate();
  assert.equal(vm.shops.selected, "22");
  vm.compare(choice);
  assert.equal(requests.length, 2);
});

test("无效、重复、越界或跨轮序号不能触发请求", async t => {
  const { vm, requests } = await present(t);
  const source = vm.shops;
  for (const picks of [[], [2], [2, 2], [0, 2], [1, 4], [1, 2, 3, 4], [1, "2"], [1, 2.5], [1, "清空对话"]]) {
    vm.compare({ source, picks });
  }
  vm.compare({ source: { ...source }, picks: [1, 2] });
  vm.listVersion = "b".repeat(32);
  vm.compare({ source, picks: [1, 2] });
  assert.equal(requests.length, 1);
});

test("授权后三店勾选和自然语言对比各重取一次位置，补查不重发", async t => {
  let reads = 0;
  locate(t, ok => ok({ coords: { longitude: 120 + ++reads / 10, latitude: 30.2 } }));
  const data = { ...page, grants: { location: true } };
  const { vm, requests, advance } = await present(t, data);
  vm.compare({ source: vm.shops, picks: [2, 1, 3] });
  await setImmediate();
  assert.equal(requests[1].body.message, "对比第2家、第1家和第3家");
  assert.equal(requests[1].body.location.x, 120.1);
  requests[1].finish({ ...data, version: 4 });
  await setImmediate();
  vm.request("第一家和第三家，晚餐哪家更安静");
  await setImmediate();
  assert.equal(requests[2].body.location.x, 120.2);
  requests[2].fail();
  await setImmediate();
  await advance(450);
  assert.equal(reads, 2);
  assert.equal(requests[3].method, "GET");
  assert.ok(requests[3].url.endsWith(requests[2].body.clientTurnId));
});

test("定位期间撤权后不提交对比或迟到的坐标", async t => {
  let done;
  locate(t, ok => { done = ok; });
  const { vm, requests } = await present(t, { ...page, grants: { location: true } });
  vm.compare({ source: vm.shops, picks: [1, 2] });
  vm.toggle("location");
  done({ coords: { longitude: 120, latitude: 30 } });
  await setImmediate();
  assert.equal(requests.length, 2);
  assert.deepEqual(requests[1].body.action, { type: "revoke", scope: "location" });
  assert.ok(!Object.hasOwn(requests[1].body, "location"));
});

test("非附近名单定位失败仍可比较其他条件，不补默认坐标", async t => {
  locate(t, (_, deny) => deny());
  const { vm, requests } = await present(t, { ...page, grants: { location: true } });
  vm.compare({ source: vm.shops, picks: [2, 1] });
  await setImmediate();
  assert.equal(vm.locateFailed, true);
  assert.ok(!Object.hasOwn(requests[1].body, "location"));
});

test("未授权时忽略对照中的距离，保留店铺坐标与地图能力", () => {
  const data = comparison();
  data.cards = page.cards.map(c => ({ ...c, distanceMeters: 0 }));
  const result = readShops(data);
  assert.equal(result.comparison.rows[1].shop.distance, "");
  assert.equal(result.rows[0].mapped, true);
  const granted = readShops({ ...data, grants: { location: true } });
  assert.equal(granted.comparison.rows[1].shop.distance, "0 米");
});

test("无效对比不能继续展示排名，仍可按原顺序查看单店", async t => {
  const data = comparison();
  data.text = "不可信的排名";
  data.comparison.rows[0].shopId = "11";
  const { vm } = await present(t, { ...data, status: "partial" });
  assert.equal(vm.shops.comparison, null);
  assert.equal(vm.shops.rows[0].name, "甲店");
  assert.equal(vm.reply.includes(data.text), false);
});

test("保留页码、地图顺序及单店，估值、同单新购单券和笔记按店号核对", () => {
  const data = comparison();
  data.text = data.comparison.summary + "按登记时段推算。";
  const shops = readShops(data);
  assert.deepEqual(shops.rows.map(s => s.id), ["11", "22", "33"]);
  assert.equal(shops.selected, "22");
  assert.equal(shops.page, 2);
  assert.equal(shops.hasMore, true);
  assert.equal(shops.bill, "");
  const result = shops.comparison;
  assert.equal(result.summary, "");
  assert.equal(result.bill, "¥125");
  assert.equal(result.notes.progress, "2/2");
  const [third, first] = result.rows;
  assert.deepEqual(result.rows.map(s => s.ordinal), [3, 1]);
  assert.equal(first.shop.name, "甲店");
  assert.equal(third.shop.price, null);
  assert.equal(third.shop.distance, "");
  assert.equal(third.shop.hours, "按登记时段推算");
  assert.equal(third.estimate, "");
  assert.equal(third.discount, "未核实规则");
  assert.equal(first.estimate, "¥120");
  assert.equal(first.offer.url, "/shop-detail.html?id=11#voucher-9007199254740997");
  assert.deepEqual([first.offer.price, first.offer.topUp, first.offer.spend], ["¥89", "¥25", "¥114"]);
  assert.equal(first.evidence[0].label, "评价有分歧");
  assert.equal(first.evidence[0].quotes[1].text, "有些吵");
  assert.equal(third.evidence[0].label, "暂无依据");
});

test("对照数据串店、错页、时段错用、券过期或私有时只撤下对照结果", () => {
  for (const change of [
    c => { c.rows[0].shopId = "22"; },
    c => { c.rows[0].ordinal = 4; },
    c => { c.rows[0] = c.rows[1]; },
    c => { c.rows.pop(); },
    c => { c.rows[1].offer.shopId = "33"; },
    c => { c.rows[1].offer.admission = "closed"; },
    c => { c.rows[1].offer.applicability = "unknown"; },
    c => { c.rows[1].offer.ownership = "held"; },
    c => { c.rows[1].offer.rulesVersion = null; },
    c => { c.rows[1].offer.payCents = -2; },
    c => { c.billCents = null; },
    c => { c.rows[1].evidence[0].citations[0].shopId = "22"; },
    c => { c.rows[1].evidence[0].citations[0].period = "工作日下午"; },
    c => {
      const first = c.rows[1].evidence[0].citations[0];
      c.rows[0].evidence[0] = { feature: "quiet", period: "晚餐", verdict: "supported",
        citations: [{ ...first, shopId: "33" }] };
    },
    c => { c.notes = null; },
  ]) {
    const data = comparison();
    change(data.comparison);
    const shops = readShops(data);
    assert.equal(shops.comparison, null);
    assert.equal(shops.selected, "22");
    assert.equal(shops.rows.length, 3);
  }
});
