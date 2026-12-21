import test from "node:test";
import assert from "node:assert/strict";

// 使用真实入口和 createApi，在 Vue 挂载及 fetch 处截断，不触发自动启动或网络请求。
let sequence = 0;
async function fixture(t, path, replies = []) {
  const requests = [];
  const location = new URL(path, "https://citylens.test");
  let app;
  const browser = {
    location,
    window: { addEventListener() {} },
    history: { replaceState(_state, _title, url) { location.href = url; } },
    sessionStorage: { getItem: () => null },
    Vue: class {
      static component() {}
      constructor({ data, methods, computed }) {
        app = Object.assign(this, data, methods);
        Object.defineProperty(this, "filteredOffers", { get: computed.filteredOffers });
        this.notify = (message, kind = "success") => { this.toast = { message, kind }; };
      }
    },
    async fetch(url, { method }) {
      // 订单页同时查询沙箱开关，本组只验证订单和模拟支付。
      if (url === "/api/voucher-order/pay/sandbox/enabled") {
        return Response.json({ success: true, data: false });
      }
      const { pathname, searchParams } = new URL(url, location);
      requests.push([method, pathname, Object.fromEntries(searchParams)]);
      return Response.json({ success: true, ...replies.shift() });
    },
  };
  if (!globalThis.navigator) browser.navigator = {};
  for (const [key, value] of Object.entries(browser)) {
    const previous = Object.getOwnPropertyDescriptor(globalThis, key);
    Object.defineProperty(globalThis, key, { configurable: true, value });
    t.after(() => {
      if (previous) Object.defineProperty(globalThis, key, previous);
      else delete globalThis[key];
    });
  }
  // 每个用例重新读取入口的查询参数和初始状态。
  await import("../scripts/app.js?flow=" + ++sequence);
  return { app, requests, location };
}

test("店铺笔记按提交的关键词翻页，清空搜索后重查全部笔记", async (t) => {
  const { app, requests } = await fixture(t, "/shop-detail.html?id=27", [
    { data: [{ id: 1 }], total: 2 },
    { data: [{ id: 2 }], total: 2 },
    { data: [{ id: 3 }], total: 7 },
  ]);
  app.shop = { id: 27 };
  app.noteQuery = "  咖啡  ";
  const first = app.loadShopNotes(true);
  await app.loadShopNotes(true);
  await first;
  assert.equal(app.notesTotal, 2);
  app.noteQuery = "未提交的输入";
  await app.loadShopNotes();
  assert.deepEqual(app.shopBlogs, [{ id: 1 }, { id: 2 }]);
  assert.equal(app.notesPage, 2);
  app.noteQuery = "  ";
  await app.loadShopNotes(true);
  assert.equal(app.noteFilter, "");
  assert.equal(app.notesPage, 1);
  assert.equal(app.notesTotal, 7);
  assert.deepEqual(app.shopBlogs, [{ id: 3 }]);
  assert.deepEqual(requests, [
    ["GET", "/api/blog/search", { shopId: "27", keyword: "咖啡", current: "1" }],
    ["GET", "/api/blog/search", { shopId: "27", keyword: "咖啡", current: "2" }],
    ["GET", "/api/blog/of/shop", { shopId: "27", current: "1" }],
  ]);
});

test("笔记搜索按去掉首尾空格后的长度校验，分页失败后可重试同一页", async (t) => {
  const { app, requests } = await fixture(t, "/shop-detail.html?id=8", [
    { data: [{ id: 4 }], total: 2 },
    { success: false, errorMsg: "笔记读取失败" },
    { data: [{ id: 5 }], total: 2 },
  ]);
  app.shop = { id: 8 };
  for (const text of [" 茶 ", "茶".repeat(41)]) {
    app.noteQuery = text;
    await app.loadShopNotes(true);
    assert.match(app.toast.message, /2 到 40/);
    assert.equal(app.toast.kind, "error");
  }
  assert.equal(requests.length, 0);
  app.noteQuery = " " + "茶".repeat(40) + " ";
  await app.loadShopNotes(true);
  assert.equal(app.noteFilter.length, 40);
  await app.loadShopNotes();
  assert.equal(app.notesError, "笔记读取失败");
  assert.equal(app.notesBusy, false);
  assert.equal(app.notesPage, 1);
  assert.deepEqual(app.shopBlogs, [{ id: 4 }]);
  await app.loadShopNotes();
  assert.equal(app.notesError, "");
  assert.deepEqual(requests[2], requests[1]);
  assert.deepEqual(app.shopBlogs, [{ id: 4 }, { id: 5 }]);
});

test("切换持有券与全部订单重置分页，保留无关 URL 参数和锚点", async (t) => {
  const { app, requests, location } = await fixture(t, "/orders.html?request=abc#detail", [
    { data: [{ order_id: "12" }], total: 1 },
    { data: [], total: 0 },
  ]);
  app.orders = [{ order_id: "11" }];
  app.orderPage = 4;
  app.orderTotal = 32;
  const pending = app.switchOrders(true);
  assert.deepEqual(app.orders, []);
  assert.equal(app.orderTotal, 0);
  assert.equal(app.orderPage, 1);
  assert.equal(app.orderLoading, true);
  await app.switchOrders(false);
  await pending;
  assert.equal(app.heldOnly, true);
  assert.equal(location.searchParams.get("tab"), "held");
  assert.equal(app.orders[0].order_id, "12");
  await app.switchOrders(true);
  await app.switchOrders(false);
  assert.equal(location.search, "?request=abc");
  assert.equal(location.hash, "#detail");
  assert.equal(app.heldOnly, false);
  assert.deepEqual(requests, [
    ["GET", "/api/voucher-order/mine/vouchers", { page: "1" }],
    ["GET", "/api/voucher-order/mine", { page: "1" }],
  ]);
});

const order = { order_id: "673265338015547409", pay_cents: 1280, mock_enabled: true };

test("模拟付款保留长订单号和分值，同一请求只提交一次，成功后刷新当前页", async (t) => {
  const { app, requests } = await fixture(t, "/orders.html?tab=held", [
    {}, { data: [{ ...order, status: 2 }], total: 11 },
  ]);
  app.orderPage = 2;
  app.dialog = { order };
  const payment = app.confirmMock();
  assert.equal(app.dialog, null);
  assert.equal(app.paying, true);
  await app.confirmMock();
  await payment;
  assert.equal(app.paying, false);
  assert.equal(app.orders[0].status, 2);
  assert.match(app.toast.message, /未发生真实扣款/);
  assert.deepEqual(requests, [
    ["POST", "/api/voucher-order/" + order.order_id + "/pay/mock", { expectedPayCents: "1280" }],
    ["GET", "/api/voucher-order/mine/vouchers", { page: "2" }],
  ]);
});

test("关闭模拟付款、正在付款或订单状态不可靠时不提交，付款失败也重新查询订单", async (t) => {
  const { app, requests } = await fixture(t, "/orders.html", [
    { success: false, errorMsg: "订单金额已变更" }, { data: [], total: 0 },
  ]);
  app.dialog = { order: { ...order, mock_enabled: false } };
  await app.confirmMock();
  app.dialog = { order };
  for (const key of ["paying", "orderLoading", "orderError"]) {
    const old = app[key];
    app[key] = key === "orderError" ? "订单暂不可用" : true;
    await app.confirmMock();
    app[key] = old;
  }
  assert.equal(requests.length, 0);
  await app.confirmMock();
  assert.deepEqual(app.toast, { message: "订单金额已变更", kind: "error" });
  assert.equal(app.paying, false);
  assert.deepEqual(requests.map(([, path]) => path), [
    "/api/voucher-order/" + order.order_id + "/pay/mock", "/api/voucher-order/mine",
  ]);
});

test("领券中心按金额及限时类型分别筛选，切回全部保留原有顺序", async (t) => {
  const { app } = await fixture(t, "/vouchers.html");
  app.offers = [
    { id: 1, type: 0, payValue: 0 },
    { id: 2, type: 1, payValue: 200 },
    { id: 3, type: 1, payValue: 0 },
    { id: 4, type: 0, payValue: 500 },
  ];
  for (const [filter, ids] of Object.entries({
    free: [1, 3], paid: [2, 4], flash: [2, 3], all: [1, 2, 3, 4],
  })) {
    app.offerFilter = filter;
    assert.deepEqual(app.filteredOffers.map((v) => v.id), ids);
  }
});

test("从店铺进入发布页时，首屏外的目标店补查后置顶，已在列表中时不重复查询", async (t) => {
  const page = Array.from({ length: 20 }, (_, i) => ({ id: i + 1 }));
  const { app, requests } = await fixture(t, "/blog-edit.html?shop=42", [
    { data: page }, { data: { id: 42 } }, { data: [{ id: 42 }] },
  ]);
  const pending = app.loadPublishShops();
  await app.loadPublishShops();
  await pending;
  assert.deepEqual(app.publishShops, [{ id: 42 }, ...page]);
  assert.equal(app.draft.shopId, "42");
  app.shopQuery = "  咖啡 ";
  await app.loadPublishShops();
  assert.deepEqual(app.publishShops, [{ id: 42 }]);
  assert.equal(app.publishShopLoading, false);
  assert.deepEqual(requests, [
    ["GET", "/api/shop/catalog", { size: "20", sort: "score" }],
    ["GET", "/api/shop/42", {}],
    ["GET", "/api/shop/catalog", { keyword: "咖啡", size: "20", sort: "score" }],
  ]);
});

test("发布页拒绝无效店铺参数，补查失败后保留首屏供重新选择", async (t) => {
  const { app, requests } = await fixture(t, "/blog-edit.html?shop=oops", [
    { data: [{ id: 2 }] }, { data: [{ id: 3 }] }, { success: false, errorMsg: "目标店铺已下架" },
  ]);
  await app.loadPublishShops();
  assert.equal(app.draft.shopId, "");
  assert.match(app.toast.message, /店铺地址无效/);
  assert.equal(requests.length, 1);
  app.draft.shopId = "99";
  await app.loadPublishShops();
  assert.equal(app.toast.message, "目标店铺已下架");
  assert.equal(app.draft.shopId, "");
  assert.deepEqual(app.publishShops, [{ id: 3 }]);
  assert.equal(app.publishShopLoading, false);
});

test("游客点击关注动态，登录后返回关注频道", async (t) => {
  const { app, location, requests } = await fixture(t, "/");
  let target;
  location.assign = (path) => { target = new URL(path, location); };
  await app.changeFeed("follow");
  assert.equal(target.pathname, "/login.html");
  assert.equal(target.searchParams.get("return"), "/?feed=follow");
  assert.equal(requests.length, 0);
});
