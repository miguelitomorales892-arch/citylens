import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { createApi } from "../scripts/api.js";
import { ShopExplorer, initialSearch } from "../scripts/shop-explorer.js";

const context = {
  clearInterval, setInterval,
  document: { createElement: () => ({ set innerHTML(value) { this.textContent = value; } }) },
};
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), context);
const { Vue } = context;
const Explorer = Vue.extend({ ...ShopExplorer, ...Vue.compile(ShopExplorer.template) });
const cafe = {
  id: 17, name: "槐影窗边咖啡", typeId: 5, area: "浮灯里",
  avgPrice: 33, score: 49, comments: 243, address: "照水巷 3 号",
};
const results = { success: true, data: [cafe], total: 1 };
function mount(t, handler = () => results) {
  const calls = [];
  const urls = [];
  const api = createApi({
    tokenProvider: () => null,
    onUnauthorized: () => assert.fail("店铺浏览不要求登录"),
    async fetchImpl(path, options) {
      const url = new URL(path, "https://example.test");
      const call = { path: url.pathname, params: Object.fromEntries(url.searchParams), ...options };
      calls.push(call);
      const body = await handler(call, calls.length);
      return new Response(typeof body === "string" ? body : JSON.stringify(body));
    },
  });
  const types = [{ id: 1, name: "美食" }, { id: 5, name: "咖啡" }];
  const view = new Explorer({ propsData: { api, types } });
  view.$on("url-change", url => urls.push(url));
  t.after(() => view.$destroy());
  return { view, calls, urls };
}
function nodes(node) {
  return [node, ...(node.children || []).flatMap(nodes)];
}
const text = view => nodes(view._render()).map(item => item.text).join("").replace(/\s+/g, " ");

test("兼容首页分类和关键词链接，不信任链接中的位置、分类别名或无效过滤值", () => {
  const filters = initialSearch("?type=5&name=手作&sort=distance&x=120&y=30&keyword=%20窗边%20");
  assert.deepEqual(filters, {
    typeId: "5", keyword: "窗边", sort: "score",
    area: "", minScore: "", maxPrice: "", hasVoucher: false,
  });
  const invalid = initialSearch("?type=9223372036854775808&area=浮灯里&maxPrice=30&hasVoucher=true");
  assert.deepEqual(invalid, initialSearch(""));
  assert.equal(initialSearch("?type=5&minScore=51&maxPrice=-10").minScore, "");
  assert.equal(initialSearch("?typeId=1").typeId, "1");
});

test("跨分类查询使用 catalog，店名提交后才生效，评分按十分制转为星级，人均价保持元", async t => {
  const { view, calls, urls } = mount(t, () => JSON.stringify(results)
    .replace('"id":17', '"id":7834673200000000011'));
  view.locate = () => assert.fail("不能在浏览时读取位置");
  view.draft = "  窗边  ";
  await view.sortBy("price");
  assert.equal(calls[0].path, "/api/shop/catalog");
  assert.deepEqual(calls[0].params, { page: "1", size: "12", sort: "price" });
  await view.search();
  assert.equal(calls[1].params.keyword, "窗边");
  assert.equal(calls[1].method, "GET");
  assert.equal(initialSearch(urls.at(-1).slice("/shop-list.html".length)).keyword, "窗边");
  assert.match(text(view), /槐影窗边咖啡.*4\.9.*243 条评价.*人均 ¥33/);
  const link = nodes(view._render()).find(node => node.tag === "a");
  assert.equal(link.data.attrs.href, "/shop-detail.html?id=7834673200000000011");
});

test("商圈来自后端，分类查询提交组合条件并可恢复，切回全部不保留不可用条件", async t => {
  const { view, calls, urls } = mount(t, call => call.path === "/api/shop/areas"
    ? { success: true, data: ["浮灯里", "晚桨桥"] } : results);
  await view.loadAreas();
  assert.equal(view.areas.length, 2);
  await view.chooseType(5);
  Object.assign(view.filters, {
    keyword: "咖啡", minScore: "45", area: "浮灯里", maxPrice: "50", hasVoucher: true,
  });
  await view.load();
  assert.equal(calls.at(-1).path, "/api/shop/search");
  assert.deepEqual(calls.at(-1).params, {
    keyword: "咖啡", sort: "score", typeId: "5", area: "浮灯里", minScore: "45",
    maxPrice: "50", hasVoucher: "true", page: "1", size: "12",
  });
  const restored = initialSearch(new URL(urls.at(-1), "https://example.test").search);
  assert.deepEqual(restored, { ...view.filters });
  await view.chooseType("");
  assert.deepEqual(calls.at(-1).params, { keyword: "咖啡", sort: "score", page: "1", size: "12" });
  await view.reset();
  assert.equal(urls.at(-1), "/shop-list.html");
});

test("点击定位后才提交坐标，5 公里查询在加载更多时复用，停用后 URL 和新请求均无坐标", async t => {
  const { view, calls, urls } = mount(t, call => ({
    success: true, total: 2, data: [{ ...cafe, id: Number(call.params.page), distance: 1350 }],
  }));
  view.locate = async () => ({ x: 0, y: 30.25 });
  await view.sortBy("distance");
  assert.equal(calls.length, 0);
  await view.chooseType(5);
  await view.sortBy("distance");
  assert.deepEqual(calls.at(-1).params, {
    page: "1", size: "12", typeId: "5", sort: "distance", x: "0", y: "30.25",
  });
  assert.match(text(view), /附近 5 公里.*1\.4 公里/);
  await view.load(true);
  assert.equal(calls.at(-1).params.page, "2");
  assert.equal(calls.at(-1).params.x, "0");
  assert.equal(view.more, false);
  await view.sortBy("score");
  assert.equal(calls.at(-1).params.x, undefined);
  assert.doesNotMatch(text(view), /公里/);
  for (const url of urls) assert.doesNotMatch(url, /(x=|y=|distance)/);
});

test("定位被拒时保留已有结果，旧定位在切换分类或离开后不得继续提交", async t => {
  const { view, calls } = mount(t);
  await view.chooseType(1);
  view.locate = async () => null;
  await view.sortBy("distance");
  assert.match(text(view), /未能获取当前位置.*槐影窗边咖啡/);
  let accept;
  view.locate = () => new Promise(resolve => { accept = resolve; });
  const first = view.sortBy("distance");
  const old = accept;
  await view.chooseType(5);
  const second = view.sortBy("distance");
  old({ x: 120, y: 30 });
  await first;
  assert.equal(view.locating, true);
  view.$destroy();
  accept({ x: 121, y: 31 });
  await second;
  assert.equal(calls.length, 2);
  assert.equal(calls.at(-1).params.x, undefined);
});

test("取消过期查询，后返回的旧请求不会覆盖搜索结果或错误提示", async t => {
  let resolve;
  const { view, calls } = mount(t, (_, index) => index === 1
    ? new Promise(done => { resolve = done; }) : results);
  const first = view.load();
  await view.chooseType(5);
  assert.equal(calls[0].signal.aborted, true);
  resolve({ success: false, errorMsg: "旧查询错误" });
  await first;
  assert.equal(view.error, "");
  assert.equal(view.rows.length, 1);
  assert.equal(view.busy, false);
});

test("加载下一页失败可重试，已加载的门店不会丢失，也不会跳页", async t => {
  const { view, calls } = mount(t, (call, index) => {
    if (index === 2) throw new Error();
    return { success: true, data: [{ ...cafe, id: Number(call.params.page) }], total: 2 };
  });
  await view.load();
  await view.load(true);
  assert.match(text(view), /槐影窗边咖啡.*重试/);
  await view.load(true);
  assert.deepEqual(calls.map(call => call.params.page), ["1", "2", "2"]);
  assert.equal(view.rows.length, 2);
  assert.equal(view.more, false);
});
