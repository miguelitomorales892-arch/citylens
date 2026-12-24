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
    document: { title: "", hidden: false },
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
      const reply = replies.shift();
      if (reply instanceof Error) throw reply;
      if (reply instanceof Response) return reply;
      return Response.json({ success: true, ...reply });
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

const unavailable = () => new Response("", {
  status: 503, headers: { "X-CityLens-Auth": "unavailable" },
});

test("身份待确认时暂停受保护页面，手动重查只发一次，恢复后按原地址读取", async (t) => {
  const { app, requests, location } = await fixture(t, "/orders.html?tab=held", [
    unavailable(), { data: { id: 42 } }, { data: [{ order_id: "7" }], total: 1 },
  ]);
  sessionStorage.getItem = () => "same-user";
  sessionStorage.removeItem = () => assert.fail("不能清除登录");
  location.assign = () => assert.fail("不能误跳登录页");
  app.checkAdminLink = app.refreshUnread = app.updateInboxConnection = () => {};
  await app.boot();
  assert.equal(app.user, null);
  assert.equal(app.userReady, false);
  assert.equal(app.loading, false);
  assert.match(app.authIssue, /登录.*暂时/);
  assert.equal(app.requireUser(), false);
  assert.deepEqual(requests.map(([, path]) => path), ["/api/user/me"]);
  await Promise.all([app.boot(), app.boot()]);
  assert.equal(app.authIssue, "");
  assert.equal(app.userReady, true);
  assert.equal(app.user.id, 42);
  assert.equal(app.orders[0].order_id, "7");
  assert.deepEqual(requests.map(([method, path]) => [method, path]), [
    ["GET", "/api/user/me"], ["GET", "/api/user/me"], ["GET", "/api/voucher-order/mine/vouchers"],
  ]);
});

test("旧版业务失败、断网或空身份都不等于过期，公开页面复核时不重复加载详情", async (t) => {
  const { app, location, requests } = await fixture(t, "/shop-detail.html?id=7", [
    { success: false, errorMsg: "private-body" }, new Error("network"), { data: null }, { data: { id: 7 } },
  ]);
  sessionStorage.getItem = () => "current";
  location.assign = () => assert.fail("不能误跳登录页");
  app.checkAdminLink = app.refreshUnread = app.updateInboxConnection = app.loadTypes = () => {};
  let visits = 0;
  app.loadShop = () => { visits++; };
  for (let i = 0; i < 3; i++) {
    await app.boot();
    assert.match(app.authIssue, /登录/);
    assert.doesNotMatch(app.authIssue, /private-body/);
    assert.equal(app.requireUser(), false);
  }
  await app.boot();
  assert.equal(app.requireUser(), true);
  assert.equal(visits, 1);
  assert.equal(requests.length, 4);
});

test("重新验证确认 401 后才清理令牌并返回原订单地址", async (t) => {
  const { app, location } = await fixture(t, "/orders.html?request=123#detail", [
    unavailable(), new Response("", { status: 401 }),
  ]);
  let token = "current", redirect;
  sessionStorage.getItem = () => token;
  sessionStorage.removeItem = () => { token = null; };
  location.assign = (path) => { redirect = new URL(path, location); };
  await app.boot();
  assert.equal(token, "current");
  assert.equal(redirect, undefined);
  await app.boot();
  assert.equal(token, null);
  assert.equal(redirect.pathname, "/login.html");
  assert.equal(redirect.searchParams.get("return"), "/orders.html?request=123#detail");
});

test("领券遇到鉴权临时故障仅提示核对，不重发订单或拿旧单当成功", async (t) => {
  const { app, requests, location } = await fixture(t, "/shop-detail.html?id=2", [unavailable()]);
  sessionStorage.getItem = () => "current";
  location.assign = () => assert.fail("不能跳转到登录或订单成功页");
  app.dialog = { voucher: { id: 3, type: 0 } };
  await app.confirmClaim();
  assert.deepEqual(requests, [["POST", "/api/voucher-order/ordinary/3", {}]]);
  assert.equal(app.toast.kind, "error");
  assert.match(app.toast.message, /核对操作结果/);
  assert.equal(app.claimBusy, "");
});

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
    { data: page }, { data: [{ id: 99 }, { id: 42 }] }, { data: [{ id: 42 }] },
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
    ["GET", "/api/shop/batch", { ids: "42" }],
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

test("笔记详情补查门店，不额外产生进店浏览记录", async t => {
  const { app, requests } = await fixture(t, "/blog-detail.html?id=8", [
    { data: { id: 8, shopId: 17 } }, { data: [] }, { data: [{ id: "17", name: "咖啡馆" }] },
  ]);
  await app.loadBlog();
  assert.equal(app.blogShop.name, "咖啡馆");
  assert.deepEqual(requests.at(-1), ["GET", "/api/shop/batch", { ids: "17" }]);
  assert.equal(requests.some(([, path]) => path === "/api/shop/17"), false);
});

test("高分店铺、热度榜、推荐与热门切换均更新登录回跳及刷新地址", async t => {
  const { app, location } = await fixture(t, "/?feed=score");
  assert.equal(app.homeView, "score");
  for (const feed of ["heat", "picks", "score", "hot"]) {
    await app.changeFeed(feed);
    assert.equal(location.search, feed === "hot" ? "" : "?feed=" + feed);
    assert.equal(app.browseUrl, "/" + location.search);
  }
  await app.changeFeed("other");
  assert.equal(app.homeView, "hot");
});

test("领券页保留合法筛选，切换类型移除过期锚点，登录后只定位选中券", async t => {
  const { app, requests, location } = await fixture(t, "/vouchers.html?filter=paid#voucher-1");
  assert.equal(app.offerFilter, "paid");
  app.changeOfferFilter("free");
  assert.equal(app.browseUrl, "/vouchers.html?filter=free");
  assert.equal(location.hash, "");
  let target;
  location.assign = path => { target = new URL(path, location); };
  app.claim({ id: "7834673200000000011", shopId: 2 }, 1);
  assert.equal(target.searchParams.get("return"), "/vouchers.html?filter=free#voucher-7834673200000000011");
  app.claim({ id: 21, shopId: 3 }, 2);
  assert.equal(target.searchParams.get("return"), "/shop-detail.html?id=3#voucher-21");
  app.changeOfferFilter("all");
  assert.equal(location.search, "");
  assert.equal(app.dialog, null);
  assert.equal(requests.length, 0);
});

test("忽略未知频道与券类型，门店登录回跳保留找店条件并定位到券", async t => {
  const { app, requests, location } = await fixture(t, "/shop-detail.html?id=2&from=type%3D1&filter=bad&feed=bad#coupons");
  assert.equal(app.offerFilter, "all");
  assert.equal(app.homeView, "hot");
  assert.equal(app.catalogBack, "/shop-list.html?type=1");
  let target;
  location.assign = path => { target = new URL(path, location); };
  app.claim({ id: 12, shopId: 2 });
  assert.equal(target.searchParams.get("return"), "/shop-detail.html?id=2&from=type%3D1&filter=bad&feed=bad#voucher-12");
  assert.equal(requests.length, 0);
});

test("首页读取笔记后再观察页尾，接近页尾时才为高分店加载优惠", async t => {
  const { app, requests } = await fixture(t, "/", [
    { data: [] }, { data: [{ id: 17 }] }, { data: [{ id: 5, shopId: 17, payValue: 0, type: 0 }] },
  ]);
  let notify;
  let disconnected = false;
  const original = globalThis.IntersectionObserver;
  t.after(() => {
    if (original) globalThis.IntersectionObserver = original;
    else delete globalThis.IntersectionObserver;
  });
  globalThis.IntersectionObserver = class {
    constructor(callback) { notify = callback; }
    observe(node) { assert.equal(node, app.$refs.footer); }
    disconnect() { disconnected = true; }
  };
  app.$refs = { footer: {} };
  app.$nextTick = () => Promise.resolve();
  await app.loadHome();
  notify([{ isIntersecting: false }]);
  assert.deepEqual(requests.map(([, path]) => path), ["/api/blog/hot", "/api/shop/catalog"]);
  notify([{ isIntersecting: true }]);
  assert.equal(disconnected, true);
  assert.deepEqual(requests.at(-1), ["GET", "/api/voucher/list/batch", { ids: "17" }]);
});

test("首页页尾只批查前三家不同门店，优先可领取的普通免费券，失败时不保留旧券", async t => {
  const { app, requests } = await fixture(t, "/", [
    { data: [
      { id: 1, shopId: 1, type: 1, payValue: 0, orderable: true },
      { id: 2, shopId: 1, type: 0, payValue: 0, orderable: false },
      { id: 3, shopId: 2, type: 0, payValue: 10, orderable: true },
      { id: 4, shopId: "3", type: 0, payValue: 0, orderable: true },
    ] },
    { success: false, errorMsg: "优惠暂不可用" },
  ]);
  await app.loadHomeOffer();
  assert.equal(requests.length, 0);
  app.homeShops = [1, "1", 2, 3, 4].map(id => ({ id }));
  await app.loadHomeOffer();
  assert.equal(app.homeOffer.id, 4);
  assert.deepEqual(requests, [["GET", "/api/voucher/list/batch", { ids: "1,2,3" }]]);
  await app.loadHomeOffer();
  assert.equal(app.homeOffer, null);
  assert.equal(requests.length, 2);
});

test("领券中心每页最多两次请求，按门店顺序去重并保留限时券状态与封面", async t => {
  const shops = Array.from({ length: 20 }, (_, i) => ({
    id: i + 1, name: "门店" + (i + 1), images: "/assets/places/tea.svg,/assets/places/park.svg",
  }));
  const { app, requests } = await fixture(t, "/vouchers.html", [
    { data: shops, total: 20 },
    { data: [
      { id: 8, type: 1, shopId: "20", orderable: false, stock: 0 },
      { id: "7", type: 0, shopId: 3, orderable: true, payValue: 0 },
      { id: 7, type: 0, shopId: 3, orderable: true, payValue: 0 },
      { id: 10, type: 0, shopId: 5, orderable: false },
      { id: 11, type: 0, shopId: 21, orderable: true },
    ] },
  ]);
  const first = app.loadOffers(true);
  await app.loadOffers();
  await first;
  await app.loadOffers();
  assert.deepEqual(requests, [
    ["GET", "/api/shop/catalog", { page: "1", size: "20", sort: "score" }],
    ["GET", "/api/voucher/list/batch", { ids: shops.map(s => s.id).join(",") }],
  ]);
  assert.deepEqual(app.offers.map(v => [v.id, v.shopName, v.catalogPage]), [
    ["7", "门店3", 1], [8, "门店20", 1],
  ]);
  assert.equal(app.offers[0].cover, "/assets/places/tea.svg");
  assert.equal(app.offers[1].orderable, false);
  assert.equal(app.offers[1].stock, 0);
  assert.equal(app.offerHasMore, false);
});

test("批量查券失败保留页码，重试去掉重复门店和跨页重复券", async t => {
  const first = { data: [{ id: 17 }], total: 22 };
  const next = { data: [{ id: 17 }, { id: "17" }, { id: 18 }], total: 22 };
  const voucher = { id: 9, type: 0, shopId: 17, orderable: true };
  const { app, requests } = await fixture(t, "/vouchers.html", [
    first, { data: [voucher] },
    next, { success: false, errorMsg: "请稍后重试" },
    next, { data: [voucher, { ...voucher, id: 10, shopId: 18 }] },
  ]);
  await app.loadOffers(true);
  await app.loadOffers();
  assert.equal(app.offerLoading, false);
  assert.equal(app.offerHasMore, true);
  assert.equal(app.offerShopsPage, 2);
  assert.equal(app.toast.message, "请稍后重试");
  assert.deepEqual(app.offers.map(v => v.id), [9]);
  await app.loadOffers();
  assert.equal(requests[2][2].page, "2");
  assert.equal(requests[4][2].page, "2");
  assert.equal(requests[5][2].ids, "17,18");
  assert.deepEqual(app.offers.map(v => [v.id, v.catalogPage]), [[9, 1], [10, 2]]);
  assert.equal(app.offerHasMore, false);
});

test("领券首屏批量请求失败可重试，无券可翻页，空门店页不请求券接口", async t => {
  const first = { data: [{ id: 1 }], total: 21 };
  const { app, requests } = await fixture(t, "/vouchers.html", [
    first, { success: false, errorMsg: "服务忙" },
    first, { data: [] },
    { data: [], total: 20 },
  ]);
  await assert.rejects(app.loadOffers(true), /服务忙/);
  assert.equal(app.offerShopsPage, 1);
  app.pageError = "服务忙";
  await app.loadOffers();
  assert.equal(app.pageError, "");
  assert.equal(app.offerHasMore, true);
  await app.loadOffers();
  assert.equal(app.offerHasMore, false);
  assert.deepEqual(app.offers, []);
  assert.equal(requests.length, 5);
  assert.equal(requests[4][1], "/api/shop/catalog");
});
