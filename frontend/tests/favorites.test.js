import test from "node:test";
import assert from "node:assert/strict";
import { createFavorites, FavoritesPage } from "../scripts/favorites.js";

const set = (object, key, value) => { object[key] = value; };
const settle = () => new Promise(resolve => setImmediate(resolve));
function pending() {
  let finish;
  const promise = new Promise(resolve => { finish = resolve; });
  return { promise, finish };
}

test("游客不查询收藏，店铺和笔记分批，同屏重复卡片合并且保留长整数", async () => {
  const calls = [];
  const store = createFavorites(async (path, { params }) => {
    calls.push([path, params]);
    return { data: params.type === "shop" ? ["7834673200000000011"] : [] };
  }, set);
  store.check("shop", 5);
  await settle();
  assert.equal(calls.length, 0);
  store.reset(7);
  store.check("shop", 5);
  store.check("shop", 5);
  store.check("shop", "7834673200000000011");
  store.check("blog", 5);
  await settle();
  assert.deepEqual(calls, [
    ["/favorite/status", { type: "shop", ids: "5,7834673200000000011" }],
    ["/favorite/status", { type: "blog", ids: "5" }],
  ]);
  assert.equal(store.state.entries["shop:7834673200000000011"].saved, true);
  assert.equal(store.state.entries["blog:5"].saved, false);
});

test("收藏与取消发送明确目标，重复点击不并发写，等待成功再换图标", async () => {
  const job = pending();
  const writes = [];
  const store = createFavorites(async (path, { method, params }) => {
    writes.push([method, path, params.saved]);
    return params.saved ? job.promise : { data: false };
  }, set);
  store.reset(2);
  const old = store.remember("blog", 9, false);
  const first = store.toggle("blog", 9);
  await store.toggle("blog", 9);
  assert.equal(old.saved, false);
  assert.equal(old.busy, true);
  job.finish({ data: true });
  assert.equal(await first, true);
  assert.equal(old.saved, true);
  assert.equal(await store.toggle("blog", 9), false);
  assert.deepEqual(writes, [["PUT", "/favorite/blog/9", true], ["PUT", "/favorite/blog/9", false]]);
});

test("切换账号时作废在途查询和写入，迟到响应不会改动新账号", async () => {
  const job = pending(), pendingWrite = pending();
  const store = createFavorites((path, { method }) => method === "PUT" ? pendingWrite.promise : job.promise, set);
  store.reset(1);
  store.check("shop", 1);
  store.remember("blog", 7, false);
  const write = store.toggle("blog", 7);
  await settle();
  store.reset(2);
  const shop = store.remember("shop", 1, false);
  job.finish({ data: [1] });
  pendingWrite.finish({ data: true });
  assert.equal(await write, undefined);
  await settle();
  assert.deepEqual(Object.keys(store.state.entries), ["shop:1"]);
  assert.equal(shop.saved, false);
});

test("写入结果不确定时只能先重查状态，不能反向重复提交", async () => {
  const paths = [];
  const store = createFavorites(async path => {
    paths.push(path);
    if (path !== "/favorite/status") throw new Error("超时");
    return { data: [6] };
  }, set);
  store.reset(3);
  store.remember("shop", 6, false);
  await assert.rejects(store.toggle("shop", 6), /超时/);
  assert.equal(store.state.entries["shop:6"].failed, true);
  await store.toggle("shop", 6);
  await settle();
  assert.equal(store.state.entries["shop:6"].saved, true);
  assert.deepEqual(paths, ["/favorite/shop/6", "/favorite/status"]);
});

test("收藏列表切换类型时取消旧查询，删空最后一页回退到有效页", async () => {
  const old = pending(), seen = [];
  const component = {
    ...FavoritesPage.methods, page: 1, size: 12, type: "shop",
    $root: { favorites: { remember: (type, id) => seen.push([type, id]) } },
    api: async (_, { params }) => {
      if (params.type === "shop") return old.promise;
      return { total: 1, data: params.page > 1 ? [] : [{ id: 73 }] };
    },
  };
  const first = component.load();
  component.type = "blog";
  await component.load(2);
  old.finish({ data: [{ id: 5 }], total: 1 });
  await first;
  assert.equal(component.page, 1);
  assert.deepEqual(seen, [["blog", 73]]);
  assert.deepEqual(component.rows, [{ id: 73 }]);
  component.removed(73);
  assert.equal(component.total, 0);
  assert.deepEqual(component.rows, []);
});
