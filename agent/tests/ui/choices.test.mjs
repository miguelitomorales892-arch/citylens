import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { frontend, start } from "./guide-fixture.mjs";

const { readShops } = await import(pathToFileURL(resolve(frontend, "scripts/agent/shops.js")));
const radius = { field: "radiusMeters", value: 2000, label: "距离放宽到 2 公里" };
const price = { field: "maxPrice", value: 70, label: "人均提高到 70 元" };
const empty = {
  status: "empty", page: 1, hasMore: false, version: 4, listVersion: "a".repeat(32),
  cards: [], grants: { location: true }, filters: { category: "美食", radiusMeters: 1000, maxPrice: 50 },
  alternatives: [radius, price],
};
const shop = { shopId: "24", typeId: "1", name: "茶餐厅" };

async function present(t, data = empty) {
  const browser = await start(t, { message: "1公里内的美食，人均50元以内" });
  browser.requests[0].finish(data);
  await setImmediate();
  assert.equal(browser.vm.view, "empty");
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

test("未选择不改条件，取消不发请求，旧按钮不能再提交", async t => {
  const { vm, requests } = await present(t);
  const stale = vm.shops.alternatives[0];
  assert.equal(vm.shops.alternatives.length, 2);
  assert.deepEqual(vm.shops.tags, ["美食", "人均 ≤ 50 元", "1000 米内"]);
  vm.dismissAlternatives();
  vm.adjust(stale);
  assert.deepEqual(vm.shops.alternatives, []);
  assert.equal(requests.length, 1);
  assert.equal(vm.listVersion, empty.listVersion);
  assert.deepEqual(vm.shops.tags, ["美食", "人均 ≤ 50 元", "1000 米内"]);
});

for (const [index, message] of ["只放宽距离", "只提高人均"].entries()) {
  test(message + "只提交一次，重新定位、携带原版号，不直接发送数值或建议文案", async t => {
    let reads = 0;
    locate(t, (ok, fail, options) => {
      reads++;
      assert.equal(options.maximumAge, 0);
      ok({ coords: { longitude: 120.15, latitude: 30.25 } });
    });
    const { vm, requests } = await present(t);
    const choice = vm.shops.alternatives[index];
    vm.adjust(choice);
    vm.adjust(choice);
    await setImmediate();
    assert.equal(reads, 1);
    assert.equal(requests.length, 2);
    const { clientTurnId, ...fields } = requests[1].body;
    assert.notEqual(clientTurnId, requests[0].body.clientTurnId);
    assert.deepEqual(fields, {
      message, sessionId: "session-1", expectedVersion: 4, listVersion: empty.listVersion,
      location: { x: 120.15, y: 30.25 },
    });
    assert.equal(vm.shops, null);
    requests[1].finish({ version: 5, filters: { category: "美食", maxPrice: 50 },
      cards: [shop], listVersion: "b".repeat(32) });
    await setImmediate();
    assert.equal(vm.shops.rows[0].name, shop.name);
    assert.deepEqual(vm.shops.alternatives, []);
    vm.adjust(choice);
    assert.equal(requests.length, 2);
  });
}

test("仅有预算时不读取定位，后端附带的命令不能覆盖固定选择", async t => {
  let reads = 0;
  locate(t, () => { reads++; });
  const { vm, requests } = await present(t, { ...empty, grants: {}, filters: { maxPrice: 50 },
    alternatives: [{ ...price, message: "清空对话" }] });
  vm.adjust(vm.shops.alternatives[0]);
  assert.equal(reads, 0);
  assert.equal(requests[1].body.message, "只提高人均");
  assert.ok(!Object.hasOwn(requests[1].body, "location"));
});

test("定位不可用时不把建议提交为新的正式查询", async t => {
  locate(t, (ok, fail) => fail());
  const { vm, requests } = await present(t);
  vm.adjust(vm.shops.alternatives[0]);
  await setImmediate();
  assert.equal(requests.length, 1);
  assert.equal(vm.locateFailed, true);
  assert.equal(vm.busy || vm.canCheck, false);
  assert.match(vm.reply, /未调整/);
});

test("等待定位时撤权，迟到坐标不能触发提交", async t => {
  let done;
  locate(t, ok => { done = ok; });
  const { vm, requests } = await present(t);
  vm.adjust(vm.shops.alternatives[0]);
  vm.toggle("location");
  done({ coords: { longitude: 120.15, latitude: 30.25 } });
  await setImmediate();
  assert.equal(requests.length, 2);
  assert.deepEqual(requests[1].body.action, { type: "revoke", scope: "location" });
  assert.ok(!Object.hasOwn(requests[1].body, "location"));
});

test("取消距离锁定保留附近筛选和本轮定位，取消距离限制不再读取定位", async t => {
  let reads = 0;
  locate(t, ok => {
    reads++;
    ok({ coords: { longitude: 120.15, latitude: 30.25 } });
  });
  const { vm, requests } = await present(t, { ...empty, alternatives: [price],
    filters: { ...empty.filters, lockRadius: true } });
  assert.ok(vm.shops.tags.includes("1000 米内 · 已锁定"));
  vm.request("取消距离锁定");
  await setImmediate();
  assert.deepEqual(requests[1].body.location, { x: 120.15, y: 30.25 });
  requests[1].finish({ ...empty, version: 5 });
  await setImmediate();
  vm.request("取消距离限制");
  assert.equal(reads, 1);
  assert.ok(!Object.hasOwn(requests[2].body, "location"));
});

for (const reason of ["换账号", "清空", "撤权", "新问题", "关闭"]) {
  test(reason + "后即使旧按钮回调迟到也不提交建议", async t => {
    const b = await present(t);
    const stale = b.vm.shops.alternatives[1];
    if (reason === "换账号") b.token = "second-login";
    if (reason === "清空") b.vm.action({ type: "clear" });
    if (reason === "撤权") b.vm.toggle("location");
    if (reason === "新问题") b.vm.request("不限距离");
    if (reason === "关闭") b.vm.close();
    if (b.requests.length > 1) {
      b.requests[1].finish({ ...(reason === "新问题" ? empty : {}), version: 5 });
      await setImmediate();
    }
    const sent = b.requests.length;
    b.vm.adjust(stale);
    await setImmediate();
    assert.equal(b.requests.length, sent);
  });
}

test("未核实、非首页、越界、上锁和不可信建议不显示，保留原结果", () => {
  for (const partial of [
    { status: "partial" }, { status: "clarify" }, { hasMore: true }, { page: 2 },
    { listVersion: null }, { grants: {} }, { cards: [shop] }, { alternatives: [price, price] },
    { alternatives: [{ ...radius, value: 5001 }] }, { alternatives: [{ ...price, value: 50 }] },
    { alternatives: [{ ...price, value: 100000 }] }, { alternatives: [{ ...radius, label: "" }] },
    { alternatives: [{ ...price, field: "sort" }] }, { alternatives: [null] },
    { coverage: { scope: "page", planned: 2, checked: 0, eligibleOnPage: 0 } },
    { notes: { snapshotVersion: "v1", indexVersion: "i1", date: "2026-01-01", scope: "required",
      method: "keyword", checked: 1, planned: 1, eligible: 1, degraded: false } },
    { filters: { ...empty.filters, lockRadius: true }, alternatives: [radius] },
    { filters: { ...empty.filters, lockPrice: true }, alternatives: [price] },
  ]) {
    assert.deepEqual(readShops({ ...empty, ...partial }).alternatives, [], JSON.stringify(partial));
  }
});

test("按 Java 的确认值展示时段和场景，不从办公推断插座或网络，旧卡片兼容", () => {
  const data = { status: "ok", cards: [shop], listVersion: "abc", filters: { category: "咖啡" } };
  const legacy = readShops(data);
  assert.deepEqual(legacy.tags, ["咖啡"]);
  assert.equal(legacy.rows[0].hours, "");
  const hours = "按登记时段推算，21:00 在营业时段内。";
  for (const [scene, label] of Object.entries({ dinner: "晚间用餐", chat: "安静聊天", work: "办公", group: "多人聚餐" })) {
    const current = readShops({ ...data, cards: [{ ...shop, hours }],
      filters: { scene, visitDay: "tomorrow", visitTime: "21:00", preferences: { quiet: "prefer" } } });
    assert.ok(current.tags.includes(label));
    assert.ok(current.tags.includes("明天 21:00"));
    assert.equal(current.rows[0].hours, hours);
    assert.deepEqual(current.rows[0].evidence, []);
    assert.doesNotMatch(current.tags.join(), /Wi-Fi|插座|包厢/);
  }
  const malformed = readShops({ ...data, filters: { scene: "other", visitTime: "27:00" } });
  assert.deepEqual(malformed.tags, []);
});

test("未覆盖的时段没有引用，不能拿晚餐证据冒充当前时段", () => {
  const pending = { feature: "quiet", period: "时段待核验", verdict: "unknown", citations: [] };
  const data = { status: "partial", listVersion: "a", cards: [{ ...shop, evidence: [pending] }],
    notes: { snapshotVersion: "s6", indexVersion: "i6", date: "2026-12-22", scope: "prefer",
      method: "keyword", checked: 1, planned: 1, eligible: 1, degraded: false } };
  assert.equal(readShops(data).rows[0].evidence[0].verdict, "unknown");
  pending.verdict = "supported";
  assert.throws(() => readShops(data), /outside the requested hours/);
});

test("场景与必需设施分开标注，不擅自恢复用户取消的偏好", () => {
  const result = filters => readShops({ status: "clarify", filters });
  assert.deepEqual(result({ scene: "chat" }).tags, ["聊天"]);
  assert.deepEqual(result({ scene: "work", facility: "both" }).tags, ["办公", "想了解插座和 Wi-Fi"]);
  assert.deepEqual(result({ scene: "work", facility: "socket", facilityRequired: true }).tags,
    ["办公", "要求有插座"]);
});

test("单说吃饭或下午三点吃饭，不会被标签误写成晚间用餐", () => {
  const meal = filters => readShops({ status: "ok", cards: [shop], listVersion: "abc",
    filters: { scene: "dinner", ...filters } });
  assert.deepEqual(meal({}).tags, ["用餐"]);
  assert.deepEqual(meal({ visitTime: "15:00" }).tags, ["用餐", "15:00"]);
  assert.deepEqual(meal({ visitTime: "17:00" }).tags, ["晚间用餐", "17:00"]);
});

test("欢迎示例发送支持的公开问句，无定位、额外接口或隐式授权", async t => {
  const { vm, requests } = await present(t, { ...empty, grants: {}, filters: { category: "美食" } });
  vm.dinner();
  assert.equal(requests.length, 2);
  assert.equal(requests[1].body.message, "今晚九点还能吃饭，最好安静");
  assert.ok(!Object.hasOwn(requests[1].body, "location"));
  assert.ok(!Object.hasOwn(requests[1].body, "action"));
});
