import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { start } from "./guide-fixture.mjs";

const shopId = "3";
const voucherId = "9007199254740995";
const first = { shopId, id: voucherId, title: "试验券", kind: "ordinary", payCents: 0,
  faceCents: 500, rules: "晚市限用一张", admission: "open", asOf: "2026-12-22T12:00:00Z",
  checkoutEnabled: true, ownership: "unchecked" };
const listVersion = "v".repeat(32);
const binding = { draftId: "a".repeat(32), idempotencyKey: "b".repeat(32) };
const submit = { ...binding, proof: "c".repeat(32) };
const created = { outcome: "created", orderId: "9007199254740997", payCents: 0, title: first.title, status: 2 };
const selection = vm => ({ shop: vm.shops.rows[0], voucher: vm.shops.rows[0].vouchers[0] });

async function offers(t, ...items) {
  const page = await start(t, { message: "第一家有券吗" });
  page.requests[0].finish({ version: 2, listVersion, selectedShopId: shopId,
    cards: [{ name: "示例店", shopId, vouchers: items.length ? items : [first] }] });
  await setImmediate();
  assert.ok(page.vm.shops);
  return page;
}

function quote(overrides = {}) {
  return { ...first, ...submit, voucherId, shopName: "示例店", expiresAtMs: Date.now()+60000, ...overrides };
}

async function prepare(t, overrides = {}) {
  const page = await offers(t, { ...first, ...overrides });
  page.vm.reviewVoucher(selection(page.vm));
  page.requests[1].finish(quote(overrides));
  await setImmediate();
  assert.equal(page.vm.checkout.state, "review");
  return page;
}

function dedicated(req, path, fields) {
  assert.equal(req.method, "POST");
  assert.equal(req.url, "/api/agent/checkout/" + path);
  assert.equal(req.headers.authorization, "fixture-login");
  assert.equal(req.cache, "no-store");
  assert.equal(req.redirect, "error");
  assert.deepEqual(req.body, fields);
}

test("旧响应、开关关闭、限时券、缺报价都仅留原页，文字确认不触发交易", async t => {
  const { vm, requests } = await offers(t, ...[
    { checkoutEnabled: undefined }, { checkoutEnabled: false }, { checkoutEnabled: "true" },
    { kind: "timed" }, { admission: "closed" }, { payCents: null }, { faceCents: 0 },
  ].map((fields, index) => ({ ...first, ...fields, id: String(index+1) })));
  const shop = vm.shops.rows[0];
  for (const voucher of shop.vouchers) {
    assert.equal(voucher.checkoutEnabled, false);
    assert.ok(voucher.url.startsWith("/shop-detail.html?"));
    vm.reviewVoucher({ shop, voucher });
  }
  vm.request("确认");
  assert.equal(requests.length, 2);
  assert.equal(requests[1].url, "/api/agent/turns");
  assert.equal(requests[1].body.message, "确认");
});

test("免费券独立草稿绑定本轮，显式点击一次，禁重发、SSE、跨名单引用和凭据入视图", async t => {
  const { vm, requests, advance } = await offers(t);
  const selected = selection(vm);
  vm.reviewVoucher({ ...selected, voucher: { ...selected.voucher } });
  assert.equal(requests.length, 1);
  vm.reviewVoucher(selected);
  vm.reviewVoucher(selected);
  assert.equal(requests.length, 2);
  dedicated(requests[1], "draft", { shopId, voucherId, clientTurnId: requests[0].body.clientTurnId,
    sessionId: "session-1", version: 2, listVersion });
  requests[1].finish(quote());
  await setImmediate();
  const card = vm.checkout;
  assert.equal(card.free, true);
  assert.equal(card.face, "¥5");
  for (const value of Object.values(submit)) assert.equal(JSON.stringify(vm).includes(value), false);
  vm.request("好的");
  vm.action({ type: "clear" });
  vm.confirmVoucher({ ...card });
  await advance(2000);
  assert.equal(requests.length, 2);
  vm.confirmVoucher(card);
  vm.confirmVoucher(card);
  vm.lookupVoucher();
  assert.equal(requests.length, 3);
  dedicated(requests[2], "confirm", submit);
  requests[2].finish(created);
  await setImmediate();
  assert.equal(vm.checkout.heading, "免费券已领取，未扣款");
  assert.equal(vm.checkout.url, "/orders.html?order=9007199254740997");
  vm.dismissVoucher();
  vm.confirmVoucher(card);
  assert.equal(vm.hasReceipt, false);
  assert.equal(requests.length, 3);
});

test("付费只创建待支付订单，不会自动进入支付", async t => {
  const { vm, requests } = await prepare(t, { payCents: 199 });
  assert.equal(vm.checkout.price, "¥1.99");
  vm.confirmVoucher(vm.checkout);
  requests[2].finish({ ...created, payCents: 199, status: 1 });
  await setImmediate();
  assert.equal(vm.checkout.heading, "已创建待支付订单");
  assert.equal(vm.checkout.status, "待支付");
  assert.equal(requests.length, 3);
});

test("确认卡显示完整副标题，核对前后条件改变均不提交", async t => {
  const subTitle = "工作日下午场";
  const { vm, requests } = await offers(t, { ...first, subTitle });
  for (const change of [undefined, "工作日全天"]) {
    vm.reviewVoucher(selection(vm));
    requests.at(-1).finish(quote({ subTitle: change }));
    await setImmediate();
    assert.equal(vm.checkout.state, "unavailable");
    vm.dismissVoucher();
  }
  vm.reviewVoucher(selection(vm));
  requests.at(-1).finish(quote({ subTitle }));
  await setImmediate();
  assert.equal(vm.checkout.state, "review");
  assert.equal(vm.checkout.subTitle, subTitle);
  selection(vm).voucher.subTitle = "工作日全天";
  vm.confirmVoucher(vm.checkout);
  assert.equal(vm.checkout.state, "unavailable");
  assert.ok(requests.slice(1).every(r => r.url.endsWith("/draft")));
});

test("历史订单读快照和当前状态，不将已核销或已退款凭据说成新领取", async t => {
  const { vm, requests } = await offers(t);
  for (const [status, label] of [[3, "已核销"], [6, "已退款"]]) {
    vm.reviewVoucher(selection(vm));
    requests.at(-1).finish(quote());
    await setImmediate();
    vm.confirmVoucher(vm.checkout);
    requests.at(-1).finish({ ...created, outcome: "existing", title: "旧名称", payCents: 200, status });
    await setImmediate();
    assert.equal(vm.checkout.title, "旧名称");
    assert.equal(vm.checkout.amount, "¥2");
    assert.equal(vm.checkout.status, label);
    assert.equal(vm.checkout.heading, "已有订单，本次未新建");
    vm.dismissVoucher();
  }
});

test("确认回包丢失，只凭原键回查，不重新确认或换键提交", async t => {
  const { vm, requests, advance } = await prepare(t);
  const old = vm.checkout;
  vm.confirmVoucher(old);
  requests[2].fail();
  await setImmediate();
  assert.equal(vm.checkout.state, "unknown");
  vm.confirmVoucher(old);
  vm.dismissVoucher();
  assert.equal(vm.hasReceipt, true);
  vm.reviewVoucher(selection(vm));
  await advance(60000);
  assert.equal(requests.length, 3);
  vm.lookupVoucher();
  dedicated(requests[3], "result", binding);
  requests[3].finish({ outcome: "pending" });
  await setImmediate();
  assert.equal(vm.checkout.state, "unknown");
  vm.lookupVoucher();
  dedicated(requests[4], "result", binding);
  requests[4].finish({ ...created, outcome: "replay", status: 3 });
  await setImmediate();
  assert.equal(vm.checkout.heading, "已查到原订单");
  assert.equal(vm.checkout.status, "已核销");
  assert.equal(vm.hasReceipt, false);
});

for (const code of [409, 503]) {
  test("确认遇到 " + code + " 保留回查，原键过期后才允许重新核对", async t => {
    const { vm, requests } = await prepare(t);
    vm.confirmVoucher(vm.checkout);
    requests[2].reject(code);
    await setImmediate();
    assert.equal(vm.checkout.state, "unknown");
    vm.lookupVoucher();
    dedicated(requests[3], "result", binding);
    requests[3].reject(409);
    await setImmediate();
    assert.equal(vm.hasReceipt, false);
    assert.equal(vm.checkout.state, "unavailable");
  });
}

test("变价、跨店、条款变化、过期、错券、凭据缺失与未获权限均无确认入口", async t => {
  const { vm, requests } = await offers(t);
  for (const update of [{ payCents: 1 }, { faceCents: 510 }, { shopId: "2" }, { title: "改名" },
    { rules: "全日限用" }, { expiresAtMs: 1 }, { voucherId: "4" }, { proof: null }, 401, 403, 409]) {
    vm.reviewVoucher(selection(vm));
    const draft = requests.at(-1);
    assert.equal(draft.url, "/api/agent/checkout/draft");
    if (typeof update === "number") draft.reject(update);
    else draft.finish(quote(update));
    await setImmediate();
    assert.equal(vm.checkout.state, "unavailable");
    vm.confirmVoucher(vm.checkout);
    vm.dismissVoucher();
  }
  assert.ok(requests.slice(1).every(r => r.url.endsWith("/draft")));
});

test("撤销、超时、旧按钮和过期名单都不能创建订单", async t => {
  const { vm, requests, advance } = await prepare(t);
  const cancelled = vm.checkout;
  vm.dismissVoucher();
  vm.confirmVoucher(cancelled);
  assert.equal(requests.length, 2);
  vm.reviewVoucher(selection(vm));
  requests[2].finish(quote());
  await setImmediate();
  const expired = vm.checkout;
  await advance(61000);
  assert.equal(vm.checkout.state, "unavailable");
  vm.confirmVoucher(expired);
  vm.dismissVoucher();
  vm.reviewVoucher(selection(vm));
  requests[3].finish(quote());
  await setImmediate();
  vm.confirmVoucher(cancelled);
  vm.listVersion = "other";
  vm.confirmVoucher(vm.checkout);
  assert.equal(vm.checkout.state, "unavailable");
  assert.equal(requests.length, 4);
});

test("换账号后不显示旧报价，不允许旧登录发出确认", async t => {
  const page = await prepare(t);
  page.token = "another-user";
  page.vm.confirmVoucher(page.vm.checkout);
  assert.equal(page.vm.checkout, null);
  assert.equal(page.vm.$refs.panel.open, false);
  assert.equal(page.requests.length, 2);
});

test("已提交后关闭或切页，中断旧回包并仅允许原登录补查", async t => {
  const page = await prepare(t);
  const { vm, requests } = page;
  vm.confirmVoucher(vm.checkout);
  document.hidden = true;
  page.visibility();
  assert.equal(requests[2].signal.aborted, true);
  requests[2].finish(created);
  await setImmediate();
  assert.equal(vm.checkout, null);
  document.hidden = false;
  vm.open();
  assert.equal(vm.hasReceipt, true);
  vm.lookupVoucher();
  dedicated(requests[3], "result", binding);
  page.token = "another-user";
  requests[3].finish(created);
  await setImmediate();
  assert.equal(vm.checkout, null);
  assert.equal(vm.hasReceipt, false);
  assert.equal(vm.$refs.panel.open, false);
});
