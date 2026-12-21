import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { ShopRanking, spreadCovers, toggleNoteLike } from "../scripts/discovery.js";

test("同页只按首图分散重复封面，保留无图笔记、原对象和各组相对顺序", () => {
  const rows = Object.freeze(["a,b", " a ,c", "", "b", null, "b,c", ""].map(
    (images, id) => Object.freeze({ id, images }),
  ));
  const result = spreadCovers(rows);
  assert.deepEqual(result.map((row) => row.id), [0, 2, 3, 4, 6, 1, 5]);
  result.forEach((row) => assert.equal(row, rows[row.id]));
  assert.deepEqual(spreadCovers([rows[1], rows[3]]), [rows[1], rows[3]]);
});

test("缺少点赞状态时先补查，已知 false 时直接点赞，两种情况都以最终详情为准", async () => {
  const id = "7834673200000000011";
  for (const isLike of [undefined, false]) {
    const calls = [];
    const fresh = { id, liked: 17, isLike: isLike === false };
    const api = async (path, options) => {
      calls.push([path, options]);
      if (options?.method === "PUT") return { success: true };
      return { data: calls.length === 1 ? { isLike: true } : fresh };
    };
    assert.equal(await toggleNoteLike(api, { id, isLike }), fresh);
    const detail = ["/blog/" + id, undefined];
    const write = ["/blog/like/" + id + "/state", { method: "PUT", params: { liked: fresh.isLike } }];
    assert.deepEqual(calls, isLike === undefined ? [detail, write, detail] : [write, detail]);
  }
});

test("详情也缺少布尔状态时不发送写请求", async () => {
  const calls = [];
  const api = async (path) => { calls.push(path); return { data: {} }; };
  await assert.rejects(toggleNoteLike(api, { id: 23 }), /无法确认点赞状态/);
  assert.deepEqual(calls, ["/blog/23"]);
});

// 使用项目自带的 Vue 渲染热榜。手动控制响应顺序，模拟已取消的请求仍然迟到。
const context = {
  clearInterval, setInterval,
  document: { createElement: () => ({ set innerHTML(text) { this.textContent = text; } }) },
};
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), context);
const { Vue } = context;
const Ranking = Vue.extend({ ...ShopRanking, ...Vue.compile(ShopRanking.template) });
const shop = { shop_id: 8, name: "湖畔茶室", heat: 32 };
const tree = (node) => [node, ...(node.children || []).flatMap(tree)];
const text = (view) => tree(view._render()).map((node) => node.text).join("");

function fixture(t) {
  const calls = [];
  const api = (path, options) => new Promise((resolve, reject) => {
    calls.push({ path, ...options, resolve, reject });
  });
  const view = new Ranking({ propsData: { api } });
  t.after(() => view.$destroy());
  return { view, calls };
}

test("首屏请求近 60 分钟，切至 5 分钟时清空旧榜，无数据时展示空态", async (t) => {
  const { view, calls } = fixture(t);
  ShopRanking.mounted.call(view);
  assert.equal(calls[0].path, "/shop/hot-ranking");
  assert.deepEqual(calls[0].params, { windowMinutes: 60, limit: 6 });
  calls[0].resolve({ data: [shop] });
  await Vue.nextTick();
  assert.match(text(view), /湖畔茶室.*热度 32/);
  const nodes = tree(view._render());
  assert.equal(nodes.find((n) => n.tag === "a").data.attrs.href, "/shop-detail.html?id=8");
  const pending = nodes.find((n) => n.key === 5).data.on.click();
  assert.deepEqual(calls[1].params, { windowMinutes: 5, limit: 6 });
  assert.doesNotMatch(text(view), /湖畔茶室/);
  calls[1].resolve({ data: [] });
  await pending;
  assert.match(text(view), /还没有店铺上榜/);
});

test("过期请求的错误和结果均不覆盖当前窗口，当前窗口报错后可以重试", async (t) => {
  const { view, calls } = fixture(t);
  const first = view.load(60);
  const second = view.load(5);
  const current = view.load(60);
  assert.ok(calls[0].signal.aborted && calls[1].signal.aborted);
  calls[0].reject(new Error("过期错误"));
  await first;
  assert.equal(view.busy, true);
  assert.equal(view.error, "");
  calls[2].reject(new Error("商家热度统计未启用"));
  await current;
  assert.match(text(view), /商家热度统计未启用/);
  const retry = view.load(view.minutes);
  calls[3].resolve({ data: [shop] });
  await retry;
  calls[1].resolve({ data: [] });
  await second;
  assert.equal(view.error, "");
  assert.match(text(view), /湖畔茶室/);
});

test("退出热榜后中止请求，迟到的响应不再写回", async (t) => {
  const { view, calls } = fixture(t);
  const pending = view.load(5);
  view.$destroy();
  assert.equal(calls[0].signal.aborted, true);
  calls[0].resolve({ data: [shop] });
  await pending;
  assert.equal(view.rows.length, 0);
});
