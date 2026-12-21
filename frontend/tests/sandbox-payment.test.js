import test from "node:test";
import assert from "node:assert/strict";
import {
  readSandboxEnabled,
  safeSandboxUrl,
  SandboxPayment,
} from "../scripts/sandbox-payment.js";

// 只向组件传入本地替身。链接中的参数是固定测试文本，不会打开浏览器或调用支付网关。
const id = "673265338015547409";
const gateway = "https://openapi-sandbox.dl.alipaydev.com/gateway.do?sign=sample%2Bvalue%3D";

function panel(api, order = { order_id: id, status: 1, pay_cents: 500 }) {
  const view = {
    ...SandboxPayment.data(),
    ...SandboxPayment.methods,
    api, order, enabled: true,
    events: [],
    $emit(event) {
      this.events.push(event);
    },
  };
  Object.defineProperty(view, "available", { get: SandboxPayment.computed.available });
  return view;
}

test("开关仅接受明确的布尔真值，免费券、已付单和丢失精度的编号都不能发起支付", async () => {
  const calls = [];
  const enabled = await readSandboxEnabled(async (url) => {
    calls.push(url);
    return { data: true };
  });
  assert.equal(enabled, true);
  assert.deepEqual(calls, ["/voucher-order/pay/sandbox/enabled"]);
  for (const data of [false, "true", null]) {
    assert.equal(await readSandboxEnabled(async () => ({ data })), false);
  }
  assert.equal(await readSandboxEnabled(async () => { throw new Error("offline"); }), false);
  const view = panel(() => assert.fail("不应发起支付请求"));
  view.enabled = false;
  assert.equal(view.available, false);
  view.enabled = true;
  for (const props of [{ pay_cents: 0 }, { status: 2 }, { order_id: Number(id) }]) {
    view.order = { order_id: id, status: 1, pay_cents: 500, ...props };
    assert.equal(view.available, false);
  }
});

test("仅保留指定 HTTPS 沙箱网关的原始签名地址，不放行生产、相似域名或缺少签名的链接", () => {
  const alternate = "https://openapi.alipaydev.com/gateway.do?sign=example";
  assert.equal(safeSandboxUrl(gateway), gateway);
  assert.equal(safeSandboxUrl(alternate), alternate);
  for (const invalid of [
    undefined, "", "/gateway.do?sign=example",
    alternate.replace("https:", "http:"),
    alternate.replace("alipaydev.com", "alipay.com"),
    alternate.replace("alipaydev.com", "alipaydev.com.example.test"),
    alternate.replace("openapi.", "user@openapi."),
    alternate.replace(".com/", ".com:8443/"),
    alternate.replace("gateway.do", "other"),
    alternate.split("?")[0],
    alternate + "&sign=second",
  ]) {
    assert.equal(safeSandboxUrl(invalid), "");
  }
});

test("生成链接不改变订单状态，按原始长编号查单成功后仅通知父组件刷新", async () => {
  const calls = [];
  const view = panel(async (url, { method, body }) => {
    calls.push({ url, method, body });
    return { data: gateway };
  });
  await Promise.all([view.submit(false), view.submit(false)]);
  assert.equal(view.link, gateway);
  assert.deepEqual(view.events, []);
  assert.equal(view.order.status, 1);
  await view.submit(true);
  assert.equal(view.link, "");
  assert.deepEqual(calls, [
    { url: "/voucher-order/" + id + "/pay/sandbox", method: "POST", body: undefined },
    { url: "/voucher-order/" + id + "/pay/sandbox/query", method: "POST", body: undefined },
  ]);
  assert.deepEqual(view.events, ["refresh"]);
  assert.equal(view.order.status, 1);
});

test("无效地址、查单异常和离开页面后迟到的响应均不应造成支付成功提示或恢复旧链接", async () => {
  let release;
  const view = panel(async () => ({ data: "https://example.test/" }));
  await view.submit(false);
  assert.equal(view.link, "");
  assert.match(view.error, /阻止跳转/);
  view.api = async () => { throw new Error("timeout"); };
  await view.submit(true);
  assert.match(view.error, /暂未确认/);
  view.api = () => new Promise((resolve) => { release = resolve; });
  const request = view.submit(false);
  SandboxPayment.beforeDestroy.call(view);
  release({ data: gateway });
  await request;
  assert.equal(view.link, "");
  assert.deepEqual(view.events, []);
});
