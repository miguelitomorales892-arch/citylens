import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { createApi } from "../scripts/api.js";
import { VoucherActions, MerchantRedeem } from "../scripts/voucher-actions.js";

// 使用随项目提供的 Vue 2，运行真实计算属性、监听器与销毁逻辑。
// 只替换网络出口，便于确认登录令牌、核销凭证和订单号在传输时各自所处的位置。
const context = { setInterval, clearInterval };
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), context);
const orderId = "8673265338015547409";
const token = "test_".padEnd(43, "A");
const paid = { order_id: orderId, status: 2, pay_cents: 1200, refundable: true };

function fixture(t, response, merchant = false) {
  const requests = [];
  const refunds = [];
  const api = createApi({
    tokenProvider: () => "session",
    onUnauthorized() {},
    async fetchImpl(url, { method, body, headers, cache, signal }) {
      requests.push({ url, method, body, headers, cache, signal });
      return new Response(JSON.stringify(await response()));
    },
  });
  const Component = context.Vue.extend(merchant ? MerchantRedeem : VoucherActions);
  const view = new Component({ propsData: { order: { ...paid }, api } });
  view.$on("refund", (number) => refunds.push(number));
  // 清除每个用例自己的凭证和到期定时器，不依赖跨用例的共享数据。
  t.after(() => view.$destroy());
  return { view, requests, refunds };
}

test("免费券也可出示凭证，未付款、已核销、无渠道记录及非法订单号不能申请退款", (t) => {
  const { view } = fixture(t, () => assert.fail("不应发起请求"));
  for (const [changes, issue, refund] of [
    [{}, true, true], [{ pay_cents: 0 }, true, false],
    [{ refundable: undefined }, true, false], [{ refundable: "true" }, true, false],
    [{ status: 1 }, false, false], [{ status: 3 }, false, false],
    [{ status: 4 }, false, false], [{ status: 5 }, false, true],
    [{ status: 5, refundable: false }, false, false],
    [{ status: 6 }, false, false], [{ order_id: Number(orderId) }, false, false],
    [{ order_id: "../another" }, false, false],
  ]) {
    view.order = { ...paid, ...changes };
    assert.equal(view.canIssue, issue);
    assert.equal(view.canRefund, refund);
  }
});

test("本人凭证沿用长订单号，不缓存、不重复申请，收起、到期或订单刷新都清空", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout", "Date"] });
  const { view, requests, refunds } = fixture(t, () => ({ success: true, data: token }));
  await Promise.all([view.issue(), view.issue()]);
  assert.equal(view.credential, token);
  assert.equal(requests.length, 1);
  assert.equal(requests[0].url, "/api/voucher-order/" + orderId + "/credential");
  assert.equal(requests[0].method, "POST");
  assert.equal(requests[0].body, undefined);
  assert.equal(requests[0].cache, "no-store");
  assert.equal(requests[0].headers.authorization, "session");
  view.clearCredential();
  assert.equal(view.credential, "");
  await view.issue();
  t.mock.timers.tick(120000);
  assert.equal(view.credential, "");
  await view.issue();
  view.order = { ...paid, status: 3 };
  await view.$nextTick();
  assert.equal(view.credential, "");
  assert.deepEqual(refunds, []);
});

test("离开订单页后，即使接口迟到也不能重新显示凭证", async (t) => {
  let release;
  const { view, requests } = fixture(t, () => new Promise((resolve) => { release = resolve; }));
  const pending = view.issue();
  view.$destroy();
  assert.equal(requests[0].signal.aborted, true);
  release({ success: true, data: token });
  await pending;
  assert.equal(view.credential, "");
});

test("凭证格式异常或服务器拒绝签发时不显示原始内容，再次点击可重新请求", async (t) => {
  const responses = [
    { success: true, data: token.slice(1) },
    { success: false, errorMsg: token },
    { success: true, data: token },
  ];
  const { view } = fixture(t, () => responses.shift());
  for (let index = 0; index < 2; index++) {
    await view.issue();
    assert.ok(view.error && !view.error.includes(token));
    assert.equal(view.credential, "");
    assert.equal(view.busy, false);
  }
  await view.issue();
  assert.equal(view.credential, token);
  assert.equal(view.error, "");
});

test("退款先确认并收起凭证，处理中重试沿用原订单号，不自行修改订单状态", async (t) => {
  for (const status of [2, 5]) {
    const { view, requests, refunds } = fixture(t, () => ({ success: true, data: "R" + orderId }));
    view.order = { ...paid, status };
    await view.$nextTick();
    await view.refund();
    assert.equal(requests.length, 0);
    if (status === 2) view.credential = token;
    view.askRefund();
    assert.equal(view.credential, "");
    await Promise.all([view.refund(), view.refund()]);
    assert.equal(requests.length, 1);
    assert.equal(requests[0].url, "/api/voucher-order/" + orderId + "/refund");
    assert.equal(requests[0].method, "POST");
    assert.equal(requests[0].body, undefined);
    assert.equal(view.order.status, status);
    assert.deepEqual(refunds, ["R" + orderId]);
  }
});

test("退款失败先通知列表重新查询，不泄露渠道原始响应，不显示已退款", async (t) => {
  const { view, refunds } = fixture(t, () => ({ success: false, errorMsg: token }));
  view.askRefund();
  await view.refund();
  assert.deepEqual(refunds, [null]);
  assert.equal(view.busy, false);
  assert.equal(view.order.status, 2);
});

test("商家核销仅在 JSON 里传门店号和凭证，失败后清空且可重试，成功只提示核销结果", async (t) => {
  let success = false;
  const { view, requests } = fixture(t, () => ({ success, data: token, errorMsg: token }), true);
  view.shops = [{ id: orderId }];
  view.toggle();
  view.shopId = "0";
  view.token = token;
  await view.redeem();
  assert.equal(requests.length, 0);
  view.shopId = orderId;
  view.token = token.slice(1);
  await view.redeem();
  assert.equal(requests.length, 0);
  view.token = " " + token + " ";
  await Promise.all([view.redeem(), view.redeem()]);
  assert.equal(requests.length, 1);
  const request = requests[0];
  assert.equal(request.url, "/api/voucher-order/redeem");
  assert.equal(request.method, "POST");
  assert.equal(request.headers.authorization, "session");
  assert.equal(request.headers["Content-Type"], "application/json");
  assert.deepEqual(JSON.parse(request.body), { shopId: orderId, token });
  assert.equal(view.token, "");
  assert.ok(view.error && !view.error.includes(token));
  success = true;
  view.token = token;
  await view.redeem();
  assert.equal(view.notice, "核销成功");
  assert.equal(view.token, "");
  assert.equal(view.error, "");
  view.token = token;
  view.toggle();
  assert.equal(view.token, "");
  assert.equal(view.notice, "");
});

test("退出商家核销时取消挂起请求，迟到的成功不能影响下一次核销", async (t) => {
  let release;
  const { view, requests } = fixture(t, () => new Promise((resolve) => { release = resolve; }), true);
  view.shops = [{ id: 12 }];
  view.toggle();
  assert.equal(view.shopId, "12");
  view.token = token;
  const pending = view.redeem();
  assert.equal(view.token, "");
  view.$destroy();
  assert.equal(requests[0].signal.aborted, true);
  release({ success: true });
  await pending;
  assert.equal(view.notice, "");
  assert.equal(view.shopId, "");
});

test("普通顾客没有核销入口，店员只能选择授权店铺", async (t) => {
  let data = [];
  const { view, requests } = fixture(t, () => ({ success: true, data }), true);
  await view.loadShops();
  view.toggle();
  assert.equal(view.open, false);
  data = [{ id: "0" }, { id: 12 }, { id: orderId }];
  await view.loadShops();
  view.toggle();
  assert.equal(view.shops.length, 2);
  assert.equal(view.shopId, "");
  view.shopId = "99";
  view.token = token;
  await view.redeem();
  assert.ok(view.error);
  assert.deepEqual(requests.map((r) => r.url), ["/api/merchant/shops", "/api/merchant/shops"]);
});
