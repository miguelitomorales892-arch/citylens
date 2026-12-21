import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { createApi } from "../scripts/api.js";
import { ShopRecommendations, readLocation } from "../scripts/shop-recommendations.js";

// 用项目自带的 Vue 编译真实模板并检查渲染出的链接。只模拟定位和 HTTP 返回，
// 不读取开发电脑的位置，不打开真实页面，也不绕开项目的请求头和长整数解析逻辑。
const read = (file) => readFileSync(new URL("../" + file, import.meta.url), "utf8");
const context = {
  clearInterval, setInterval,
  document: { createElement: () => ({ set innerHTML(text) { this.textContent = text; } }) },
};
runInNewContext(read("vendor/vue.js"), context);
const { Vue } = context;
const Recommendation = Vue.extend({ ...ShopRecommendations, ...Vue.compile(ShopRecommendations.template) });
const ordinary = "/api/shop/recommendations?limit=6";
const example = {
  id: 23, name: "湖畔茶室", area: "西湖区", type_id: 5, score: 46,
  reason: "近七天热门", distance_m: null, rank_score: 0.23,
};

function fixture(t, reply, token = null) {
  const requests = [];
  const api = createApi({
    tokenProvider: () => token,
    onUnauthorized: () => assert.fail("公开的推荐列表不能强制游客登录"),
    async fetchImpl(url, options) {
      requests.push({ url, ...options });
      const result = await reply(requests.length);
      return new Response(typeof result === "string" ? result : JSON.stringify(result));
    },
  });
  const view = new Recommendation({ propsData: { api, typeName: (id) => "品类" + id } });
  t.after(() => view.$destroy());
  return { view, requests };
}

function nodes(node) {
  return [node, ...(node.children || []).flatMap(nodes)];
}

// 浏览器将标签间的换行和连续空格合并显示。断言按可见文本核对，避免模板缩进干扰。
const text = (view) => nodes(view._render()).map((item) => item.text).join("").replace(/\s+/g, " ");
const links = (view) => nodes(view._render()).filter((item) => item.tag === "a")
  .map((item) => item.data.attrs.href);

test("首页保留精选好店，游客首屏不申请定位，推荐理由、顺序和长店铺编号按真实响应展示", async (t) => {
  const html = read("index.html");
  const page = Vue.compile(html.slice(html.indexOf('<div id="app"'), html.indexOf("</body>")).trim());
  assert.match(page.render.toString(), /shop-recommendations/);
  assert.match(page.render.toString(), /homeShops/);
  const raw = JSON.stringify({ success: true, data: [
    example, { ...example, id: 24, rank_score: 0.9 }, { ...example, id: "1&extra=bad" },
  ] }).replace('"id":24', '"id":7834673200000000011');
  const { view, requests } = fixture(t, () => raw);
  view.locate = () => assert.fail("页面首次访问不应申请定位");
  await view.load();
  assert.equal(requests[0].url, ordinary);
  assert.equal(requests[0].headers.authorization, undefined);
  assert.deepEqual(links(view), ["/shop-detail.html?id=23", "/shop-detail.html?id=7834673200000000011"]);
  assert.match(text(view), /湖畔茶室.*4\.6.*品类5.*西湖区.*近七天热门/);
  assert.doesNotMatch(text(view), /0 米|公里/);
});

test("只有主动定位的本次请求带上经度 x 和纬度 y，取消后不复用坐标", async (t) => {
  const { view, requests } = fixture(t, () => ({
    success: true, data: [{ ...example, distance_m: 1580.7, reason: "距离较近" }],
  }), "logged-in");
  let prompts = 0;
  view.locate = () => readLocation({
    getCurrentPosition(success) {
      prompts++;
      success({ coords: { longitude: 120.15, latitude: 30.25 } });
    },
  });
  // 同一次定位尚未完成时，连击也只能申请一次权限和一次查询。
  await Promise.all([view.load(true), view.load(true)]);
  assert.equal(requests.length, 1);
  assert.equal(requests[0].url, ordinary + "&x=120.15&y=30.25");
  assert.equal(requests[0].headers.authorization, "logged-in");
  assert.match(text(view), /不使用位置.*距离较近.*1\.6 公里/);
  assert.equal(view.distance(0), "0 米");
  assert.equal(view.distance(683.4), "683 米");
  assert.equal(view.distance(null), "");
  await view.load(false);
  assert.equal(prompts, 1);
  assert.equal(requests[1].url, ordinary);
  assert.doesNotMatch(text(view), /1\.6 公里/);
});

test("拒绝、超时、不支持和无效位置均使用普通推荐，零经纬度合法", async (t) => {
  const { view, requests } = fixture(t, () => ({ success: true, data: [example] }));
  const position = (longitude, latitude) => ({
    getCurrentPosition(success) { success({ coords: { longitude, latitude } }); },
  });
  for (const geo of [
    { getCurrentPosition(_, fail) { fail({ code: 1 }); } },
    { getCurrentPosition(_, fail) { fail({ code: 3 }); } },
    undefined, position(181, 30), position(120, 91), position(120), position(NaN, 30),
  ]) {
    view.locate = () => readLocation(geo);
    await view.load(true);
    assert.equal(requests.at(-1).url, ordinary);
    assert.match(text(view), /未获取到位置.*湖畔茶室/);
  }
  assert.deepEqual(await readLocation(position(0, 0)), { x: 0, y: 0 });
});

test("网络失败允许重试，空候选可转到全部好店，重试不自动发送上次位置", async (t) => {
  const { view, requests } = fixture(t, (n) => {
    if (n === 1) throw new Error("网络异常");
    return { success: true, data: n === 2 ? [] : [example] };
  });
  view.locate = async () => ({ x: 120, y: 30 });
  await view.load(true);
  assert.match(text(view), /重试/);
  assert.doesNotMatch(text(view), /暂无推荐店铺/);
  await view.load();
  assert.equal(requests[1].url, ordinary);
  assert.match(text(view), /暂无推荐店铺/);
  assert.deepEqual(links(view), ["/shop-list.html"]);
  await view.load();
  assert.match(text(view), /湖畔茶室/);
});

test("切换榜单后到达的定位回调不得再发请求，退出前发出的响应不再写回", async (t) => {
  let accept;
  const first = fixture(t, () => ({ success: true, data: [example] }));
  first.view.locate = () => new Promise((resolve) => { accept = resolve; });
  const pending = first.view.load(true);
  first.view.$destroy();
  accept({ x: 120, y: 30 });
  await pending;
  assert.equal(first.requests.length, 0);

  const second = fixture(t, () => new Promise((resolve) => { accept = resolve; }));
  const loading = second.view.load();
  second.view.$destroy();
  assert.equal(second.requests[0].signal.aborted, true);
  accept({ success: true, data: [example] });
  await loading;
  assert.equal(second.view.rows.length, 0);
});
