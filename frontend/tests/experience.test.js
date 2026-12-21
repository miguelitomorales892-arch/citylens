import test from "node:test";
import assert from "node:assert/strict";
import {
  cacheSummary,
  readSource,
  receiptsComplete,
  receiptCount,
  sameOrder,
} from "../scripts/experience-helpers.js";

// 只替代 Vue 的注册入口，直接执行体验页原有的方法。测试结束后恢复全局环境，
// 不依赖浏览器计时器，也不把页面判断复制到测试里。
let experience;
const previousVue = globalThis.Vue;
try {
  globalThis.Vue = {
    component(name, component) {
      if (name === "experience-page") experience = component;
    },
  };
  await import("../scripts/experience.js");
} finally {
  if (previousVue === undefined) delete globalThis.Vue;
  else globalThis.Vue = previousVue;
}

function orderPage(type, api) {
  return {
    ...experience.data(),
    ...experience.methods,
    lastVoucher: { id: 17, type },
    orderId: "673265338015547408",
    user: { id: 1 },
    capabilities: { mqEnabled: true },
    waits: 0,
    async wait() {
      this.waits++;
    },
    api,
  };
}

test("普通单和秒杀单分别识别自己的回执，不能拿其他事件或空回执提前结束轮询", async () => {
  for (const [type, kind, unrelated] of [
    [1, "SECKILL_FULFILL", "ORDER_CREATED"],
    [0, "ORDER_CREATED", "SECKILL_FULFILL"],
  ]) {
    let polls = 0;
    const page = orderPage(type, async (path) => {
      if (path.includes("/requests/")) return { data: { state: "SUCCESS" } };
      if (path.startsWith("/experience/orders/")) {
        // 首次只有其他事件收到回执，第二次目标事件才被消费。
        const received = polls++ > 0;
        return {
          data: [
            { kind: unrelated, state: "DONE", inbox_count: 1 },
            { kind, state: received ? "DONE" : "SENT", inbox_count: received ? 1 : 0 },
          ],
        };
      }
      return { data: { status: 1 } };
    });
    await page.pollOrder();
    assert.equal(page.waits, 1);
    assert.match(page.orderMessage, /已有 Inbox 消费回执/);
    assert.equal(page.order.status, 1);
  }
});

test("秒杀履约已有回执时立即结束，不显示回执未齐或支付成功", async () => {
  // 真实秒杀成功时只有履约事件，页面不应再等普通券的创建事件。
  const page = orderPage(1, async (path) => {
    if (path.includes("/requests/")) return { data: { state: "SUCCESS" } };
    if (path.startsWith("/experience/")) {
      return { data: [{ kind: "SECKILL_FULFILL", state: "DONE", inbox_count: 1 }] };
    }
    return { data: { status: 1 } };
  });
  await page.pollOrder();
  assert.equal(page.waits, 0);
  assert.match(page.orderMessage, /履约事件已有 Inbox 消费回执/);
  assert.doesNotMatch(page.orderMessage, /尚未齐全|支付成功/);
});

test("重复提交返回新单时，主订单和事件改查新号，同时保留两次单号对比", async () => {
  // 两个长整型 ID 只差一位。若转成普通数字比较，旧单和新单可能被误判为相同。
  const previous = "673265338015547408";
  const returned = "673265338015547409";
  const queries = [];
  const page = orderPage(0, async (path, options) => {
    if (options?.method === "POST") return { data: returned };
    queries.push(path);
    if (path.startsWith("/experience/orders/")) {
      return { data: [{ kind: "ORDER_CREATED", inbox_count: 1 }] };
    }
    return { data: { id: path.split("/").pop(), status: 1 } };
  });
  page.order = { id: previous, status: 4 };
  await page.submitOrder(true);
  assert.deepEqual(page.duplicate, { previous, returned, same: false });
  assert.equal(page.orderId, returned);
  assert.equal(page.order.id, returned);
  assert.deepEqual(queries, [
    "/voucher-order/" + returned,
    "/experience/orders/" + returned,
  ]);
  // 新单仍有效时再次提交，后端返回本次有效单号，应按同一单展示。
  await page.submitOrder(true);
  assert.deepEqual(page.duplicate, { previous: returned, returned, same: true });
});

test("新单详情读取失败时，不把旧单的状态和回执挂到新单号下", async () => {
  const page = orderPage(0, async (path, options) => {
    if (options?.method === "POST") return { data: "42" };
    throw new Error("详情查询超时");
  });
  page.order = { status: 4 };
  page.progress = [{ kind: "ORDER_CLOSED" }];
  await page.submitOrder(true);
  assert.equal(page.orderId, "42");
  assert.equal(page.order, null);
  assert.deepEqual(page.progress, []);
  assert.match(page.error, /查询超时/);
});

test("cache summary counts observed hits and loads without inventing unvisited layers", () => {
  const samples = [
    {
      reads: [
        {
          events: [
            { layer: "jvm", result: "miss" },
            { layer: "mysql", result: "load" },
          ],
        },
        { events: [{ layer: "scope", result: "hit" }] },
      ],
    },
  ];
  assert.deepEqual(cacheSummary(samples), {
    requests: 1,
    reads: 2,
    scopeHits: 1,
    mysqlLoads: 1,
  });
  assert.equal(readSource(samples[0].reads[0]), "MySQL");
  assert.equal(
    readSource({ events: [{ layer: "redis", result: "miss" }] }),
    "未采样",
  );
});

test("Kafka success requires every requested event persisted for the selected shop", () => {
  const rows = [
    { eventId: "a", shopId: 1, state: "PERSISTED" },
    { eventId: "b", shopId: 1, state: "PENDING" },
    { eventId: "unrequested", shopId: 1, state: "PERSISTED" },
  ];
  assert.equal(receiptsComplete(["a", "b"], rows, 1), false);
  assert.equal(receiptCount(["a", "b"], rows, 1), 1);
  rows[1].state = "PERSISTED";
  assert.equal(receiptsComplete(["a", "b"], rows, "1"), true);
  assert.equal(receiptsComplete(["a", "b"], rows, 2), false);
});

test("empty or duplicated event IDs cannot appear as a successful batch", () => {
  assert.equal(receiptsComplete([], [], 1), false);
  const row = { eventId: "a", shopId: 1, state: "PERSISTED" };
  assert.equal(receiptsComplete(["a", "a"], [row, row], 1), false);
  assert.equal(receiptCount(["a"], [row, row], 1), 1);
});

test("idempotency compares exact Java Long IDs rather than rounded numbers", () => {
  assert.equal(sameOrder("339587467398192145", "339587467398192145"), true);
  assert.equal(sameOrder("339587467398192145", "339587467398192146"), false);
  assert.equal(sameOrder(null, null), false);
});
