import test from "node:test";
import assert from "node:assert/strict";
import { OrderHistory, orderStatusName, transitionTitle } from "../scripts/order-history.js";

// 直接调用订单页组件的方法，网络替身只模拟服务端返回值。
const id = "673265338015547409";
function card(api) {
  return {
    ...OrderHistory.data(),
    ...OrderHistory.methods,
    order: { order_id: id, pay_cents: 0 },
    api,
  };
}

test("六个状态与业务一致，免费券进入可使用时不表示扣款", () => {
  assert.deepEqual([1, 2, 3, 4, 5, 6].map(orderStatusName),
    ["待支付", "可使用", "已核销", "已关闭", "退款中", "已退款"]);
  assert.equal(transitionTitle({ from_status: null, to_status: 2 }, 0),
    "创建订单 → 可使用（免费券，未扣款）");
  assert.equal(transitionTitle({ from_status: 1, to_status: 2 }, 500), "待支付 → 可使用");
  assert.equal(transitionTitle({ to_status: 2 }, null), "创建订单 → 可使用");
});

test("只在展开时查询本人流水，保留原始长编号，历史订单允许无记录", async () => {
  const paths = [];
  const order = card(async (path) => {
    paths.push(path);
    return { data: [] };
  });
  assert.equal(paths.length, 0);
  await order.toggleHistory();
  assert.deepEqual(paths, ["/voucher-order/" + id + "/history"]);
  assert.equal(order.expanded, true);
  assert.deepEqual(order.rows, []);
  assert.equal(order.error, "");
  order.toggleHistory();
  // 已经损失精度的输入不能拼成另一个用户的订单路径。
  order.order.order_id = Number(id);
  await order.toggleHistory();
  assert.equal(paths.length, 1);
  assert.match(order.error, /编号异常/);
});

test("失败后可以重试，状态更新时仅重载已展开的卡片", async () => {
  let count = 0;
  const rows = [{ from_status: 1, to_status: 4, reason: "超时关闭", business_ref: id }];
  const order = card(async () => {
    if (++count === 1) throw new Error("服务暂不可用");
    return { data: rows };
  });
  await order.toggleHistory();
  assert.match(order.error, /暂不可用/);
  await order.loadHistory();
  assert.equal(order.error, "");
  assert.deepEqual(order.rows, rows);
  OrderHistory.watch.order.call(order);
  assert.equal(count, 3);
  order.toggleHistory();
  OrderHistory.watch.order.call(order);
  assert.equal(count, 3);
});

test("收起后迟到的响应不能覆盖第二次展开的最新状态", async () => {
  // 测试替身故意忽略终止信号并返回旧结果，检查组件自身能否识别竞态。
  let release;
  let signal;
  const order = card((_, request) => {
    if (signal) return { data: [{ to_status: 3 }] };
    signal = request.signal;
    return new Promise((resolve) => { release = resolve; });
  });
  const first = order.toggleHistory();
  order.toggleHistory();
  assert.equal(signal.aborted, true);
  await order.toggleHistory();
  release({ data: [{ to_status: 2 }] });
  await first;
  assert.deepEqual(order.rows, [{ to_status: 3 }]);
  assert.equal(order.busy, false);
});
