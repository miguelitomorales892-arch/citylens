import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { ShopExplorer, initialMap, initialSearch, catalogReturn } from "../scripts/shop-explorer.js";
import { captionPlacement, coordinates, pinGroups, ShopMap } from "../scripts/shop-map.js";

const context = {
  document: { createElement: () => ({ set innerHTML(value) { this.textContent = value; } }) },
};
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), context);
const { Vue } = context;
const compile = options => Vue.extend({ ...options, ...Vue.compile(options.template) });
const Explorer = compile(ShopExplorer);
const Viewer = compile(ShopMap);
const shop = { id: 1, name: "湖边书店", x: 120.14, y: 30.25, area: "湖边", address: "花园路" };

function explorer(t, search = "", total = 22) {
  const requests = [];
  const urls = [];
  const view = new Explorer({ propsData: {
    api: async (path, { params }) => {
      requests.push({ path, ...params });
      const start = (params.page - 1) * params.size;
      const data = Array.from({ length: Math.min(total - start, params.size) }, (_, i) => ({ ...shop, id: start + i + 1 }));
      return { data, total };
    },
  } });
  view.view = initialMap(search);
  view.filters = initialSearch(search);
  view.$on("url-change", url => urls.push(url));
  t.after(() => view.$destroy());
  return { view, requests, urls };
}

test("地图将经纬度转成纬经顺序，略过缺失值、无效值和两极，保留 0", () => {
  assert.deepEqual(coordinates(shop), [30.25, 120.14]);
  assert.deepEqual(coordinates({ x: 0, y: 0 }), [0, 0]);
  for (const point of [null, {}, { x: null, y: 30 }, { x: "1", y: 30 }, { x: 31, y: 120 },
    { x: NaN, y: 30 }, { x: 180.1, y: 40 }, { x: -180, y: 86 }]) {
    assert.equal(coordinates(point), null);
  }
});

test("相邻标记按显示间距分组，选中门店优先，放大后分开", () => {
  const points = [{ x: 100, y: 80, index: 1 }, { x: 122, y: 65, index: 2 }, { x: 143, y: 173, index: 3 }];
  assert.deepEqual(pinGroups(points, 2).map(group => group.indices), [[2, 1], [3]]);
  const zoomed = points.map(p => ({ ...p, x: p.x * 2, y: p.y * 2 }));
  assert.equal(pinGroups(zoomed, 2).length, 3);
  assert.equal(points[0].index, 1);
});

test("同一地址的多家店在最大缩放时仍可循序切换", () => {
  const points = [0, 1, 2].map(index => ({ index, x: 10, y: 10 }));
  const visited = [];
  const viewer = {
    current: 0, choose(i) { visited.push(i); this.current = i; },
    map: { getZoom: () => 19, getMaxZoom: () => 19 },
  };
  for (let i = 0; i < 3; i++) ShopMap.methods.openGroup.call(viewer, pinGroups(points, viewer.current)[0].indices);
  assert.deepEqual(visited, [1, 2, 0]);
});

test("列表切换到地图不重复查店，点进详情再返回时恢复筛选、分页和选中门店", async t => {
  const { view, requests, urls } = explorer(t, "?type=1&hasVoucher=true&sort=price");
  await view.load();
  view.setMap(true);
  assert.equal(requests.length, 1);
  assert.equal(urls.at(-1), "/shop-list.html?type=1&sort=price&hasVoucher=true&view=map");
  await view.load(true);
  view.selectMapShop(21);
  assert.equal(urls.at(-1), "/shop-list.html?type=1&sort=price&hasVoucher=true&view=map&pages=2&focus=21");
  const from = new URL(view.detailUrl(21), "https://citylens.test").searchParams.get("from");
  const back = catalogReturn(from);
  assert.equal(back, urls.at(-1));
  const restored = explorer(t, new URL(back, "https://citylens.test").search);
  await restored.view.load(false, restored.view.view.pages);
  assert.deepEqual(restored.requests.map(request => request.page), [1, 2]);
  assert.ok(restored.requests.every(request => request.path === "/shop/search" && request.hasVoucher));
  assert.equal(restored.view.rows.length, 22);
  assert.equal(restored.view.view.focus, "21");
  await view.chooseType(2);
  assert.equal(view.view.focus, "");
  assert.equal(view.view.pages, 1);
  assert.ok(view.view.map);
  view.setMap(false);
  assert.doesNotMatch(urls.at(-1), /view=|pages=|focus=/);
});

test("地图不接受链接中的定位，不重放附近查询，限制恢复页数和门店编号", async t => {
  assert.deepEqual(initialMap("?view=other&pages=5&focus=1"), { map: false, pages: 1, focus: "" });
  const from = "type=1&view=map&pages=100&focus=9223372036854775808&sort=distance&x=120&y=30";
  assert.equal(catalogReturn(from), "/shop-list.html?type=1&view=map");
  const { view, requests } = explorer(t, from);
  view.locate = () => assert.fail("打开地图不得请求位置权限");
  await view.load(false, view.view.pages);
  assert.equal(requests.length, 1);
  assert.equal(requests[0].x, undefined);
  view.locate = async () => ({ x: 120, y: 30 });
  await view.sortBy("distance");
  assert.equal(requests.at(-1).x, 120);
  assert.doesNotMatch(view.detailUrl(1), /distance|120|30/);
});

test("恢复地图达到结果总数时及时结束，防止空翻页", async t => {
  const { view, requests, urls } = explorer(t, "?view=map&pages=5", 3);
  await view.load(false, view.view.pages);
  assert.equal(requests.length, 1);
  assert.equal(urls.at(-1), "/shop-list.html?view=map");
  assert.equal(view.more, false);
});

test("没有坐标的门店在地图卡片里仍能查看，浏览时无需定位", t => {
  const rows = [shop, { id: 9, name: "待定位咖啡店", score: 48 }];
  const view = new Viewer({ propsData: {
    rows, total: 2, selected: "9", detailUrl: id => "/shop-detail.html?id=" + id, distance: () => "",
  } });
  t.after(() => view.$destroy());
  const walk = node => [node, ...(node.children || []).flatMap(walk)];
  const tree = walk(view._render());
  assert.match(tree.map(node => node.text).join(""), /暂无有效坐标/);
  assert.equal(tree.filter(node => node.tag === "a")[1].data.attrs.href, "/shop-detail.html?id=9");
  assert.equal(view.mappedCount, 1);
  assert.equal(view.current, 1);
  let selected;
  view.$on("select", id => { selected = id; });
  view.step(1);
  assert.equal(selected, 1);
});

test("选中门店名避开邻近图钉及控件，四周拥挤时隐藏悬浮标签", () => {
  const pin = { x: 210, y: 150 };
  const groups = [pin];
  const placement = () => captionPlacement(pin, groups, { x: 440, y: 325 }, "附近书店");
  assert.equal(placement().direction, "top");
  groups.push({ x: 210, y: 100 });
  assert.equal(placement().direction, "bottom");
  groups.push({ x: 210, y: 210 });
  assert.equal(placement().direction, "left");
  groups.push({ x: 155, y: 150 }, { x: 265, y: 150 });
  assert.equal(placement(), null);
});
