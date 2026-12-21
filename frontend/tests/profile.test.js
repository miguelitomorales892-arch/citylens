import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { createApi } from "../scripts/api.js";
import { AuthorConnections, DailySign, ProfileBio, ProfileInterests } from "../scripts/profile.js";

const browser = {
  clearInterval, setInterval,
  document: { createElement: () => ({ set innerHTML(text) { this.textContent = text; } }) },
};
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), browser);
const { Vue } = browser;

function fixture(t, component, respond, props = {}) {
  const requests = [];
  const api = createApi({
    tokenProvider: () => "member-session",
    onUnauthorized: () => {},
    async fetchImpl(url, options) {
      requests.push({ url, ...options });
      const result = await respond(requests.length);
      return new Response(typeof result === "string" ? result : JSON.stringify(result));
    },
  });
  const View = Vue.extend({ ...component, ...Vue.compile(component.template) });
  const view = new View({ propsData: { ...props, api } });
  t.after(() => view.$destroy());
  return { view, requests };
}

const tree = (node) => [node, ...(node.children || []).flatMap(tree)];
const visible = (view) => tree(view._render()).map((node) => node.text).join("").replace(/\s+/g, " ").trim();
const links = (view) => tree(view._render()).filter((node) => node.tag === "a").map((node) => node.data.attrs.href);
const calls = (requests) => requests.map((request) => request.method + " " + request.url);
const ok = (data) => ({ success: true, data });
const failure = { success: false, errorMsg: "服务暂不可用" };

test("本月连续签到天数来自服务端，重新进入页面后不重复提交", async (t) => {
  const { view, requests } = fixture(t, DailySign, () => ok(4));
  await view.sync();
  assert.match(visible(view), /本月连续签到 4 天.*今日已签到/);
  await view.sync(true);
  assert.deepEqual(calls(requests), ["GET /api/user/sign/count"]);
  assert.equal(tree(view._render()).find((node) => node.tag === "button").data.attrs.disabled, true);
});

test("快速连点只签到一次，再查本月天数而不是前端累加", async (t) => {
  const { view, requests } = fixture(t, DailySign, (n) => [ok(0), ok(), ok(6)][n - 1]);
  await view.sync();
  assert.match(visible(view), /今日签到/);
  await Promise.all([view.sync(true), view.sync(true)]);
  assert.deepEqual(calls(requests), ["GET /api/user/sign/count", "POST /api/user/sign", "GET /api/user/sign/count"]);
  assert.match(visible(view), /连续签到 6 天.*今日已签到/);
});

test("签到成功后统计请求失败，重试只重新确认天数", async (t) => {
  const { view, requests } = fixture(t, DailySign, (n) => [ok(0), ok(), failure, ok(1)][n - 1]);
  await view.sync();
  await view.sync(true);
  assert.match(visible(view), /签到成功，天数待更新.*重新查询/);
  await view.sync();
  assert.match(visible(view), /连续签到 1 天.*今日已签到/);
  assert.equal(requests.filter((request) => request.method === "POST").length, 1);
});

test("兴趣顺序、行为明细与分类链接取自本人偏好，主动更新才触发重算", async (t) => {
  const rows = [
    { type_id: 5, score: 4.6, actions: { VISIT: 3, CLAIM: 1 } },
    { type_id: 1, score: 2, actions: { COMMENT: 1 } },
    { type_id: 6, score: 1.5, actions: { PAID: 1 } },
    { type_id: 9, score: 0.8, actions: { VISIT: 1 } },
    { type_id: "8&sort=price", score: 0.5, actions: { VISIT: 1 } },
  ];
  const { view, requests } = fixture(t, ProfileInterests, (n) => ok({
    interests: n === 1 ? rows : rows.slice(0, 1),
  }), { types: [{ id: 5, name: "咖啡" }, { id: 1, name: "美食" }] });
  await view.load();
  assert.match(visible(view), /咖啡.*浏览 3 次 · 领券 1 次.*美食.*评论 1 次.*付款 1 次/);
  assert.deepEqual(links(view), [5, 1, 6].map((id) => "/shop-list.html?type=" + id));
  view.expanded = true;
  assert.deepEqual(links(view), [5, 1, 6, 9].map((id) => "/shop-list.html?type=" + id));
  await Promise.all([view.load(true), view.load(true)]);
  assert.deepEqual(calls(requests), ["GET /api/user/interests", "POST /api/user/interests/rebuild"]);
  assert.ok(requests.every((request) => request.body === undefined && request.headers.authorization === "member-session"));
  assert.deepEqual(links(view), ["/shop-list.html?type=5"]);
  assert.match(visible(view), /偏好已更新/);
});

test("区分空兴趣和临时错误，重算失败仍展示上次返回的分类", async (t) => {
  const responses = [failure, ok({ interests: [] }), ok({ interests: [{ type_id: 6, score: 1 }] }), failure];
  const { view } = fixture(t, ProfileInterests, () => responses.shift());
  await view.load();
  assert.match(visible(view), /无法读取兴趣偏好/);
  assert.doesNotMatch(visible(view), /还没有兴趣记录/);
  await view.load();
  assert.match(visible(view), /还没有兴趣记录/);
  assert.deepEqual(links(view), ["/shop-list.html"]);
  await view.load(true);
  await view.load(true);
  assert.match(visible(view), /更新失败/);
  assert.deepEqual(links(view), ["/shop-list.html?type=6"]);
});

test("作者页按长编号读写关注状态，展开后才请求共同关注", async (t) => {
  const authorId = "8338782332456123001";
  const { view, requests } = fixture(t, AuthorConnections, (n) => [
    ok(false), ok(), ok(),
    '{"success":true,"data":[{"id":8338782332456123031,"nickName":"溪桥"},{"id":"1&extra=bad"}]}',
  ][n - 1], { authorId });
  await view.sync();
  await Promise.all([view.sync(true), view.sync(true)]);
  assert.match(visible(view), /取消关注/);
  await view.sync(true);
  assert.match(visible(view), /关注作者/);
  assert.equal(requests.length, 3);
  await view.showCommon();
  assert.match(visible(view), /溪桥/);
  assert.deepEqual(links(view), ["/other-info.html?id=8338782332456123031"]);
  assert.deepEqual(calls(requests), [
    "GET /api/follow/or/not/" + authorId,
    "PUT /api/follow/" + authorId + "/true",
    "PUT /api/follow/" + authorId + "/false",
    "GET /api/follow/common/" + authorId,
  ]);
});

test("关注状态未知时先重新查询，不把查询失败视作未关注", async (t) => {
  const { view, requests } = fixture(t, AuthorConnections, (n) => [failure, ok(true), ok([])][n - 1], { authorId: 6 });
  await view.sync();
  assert.match(visible(view), /重查关注状态/);
  await view.sync(true);
  assert.match(visible(view), /取消关注/);
  await view.showCommon();
  assert.match(visible(view), /暂时没有共同关注的作者/);
  assert.ok(requests.every((request) => request.method === "GET"));
});

test("个人资料只展示对应作者的城市与简介，未填写资料时不显示空面板", async (t) => {
  const info = { userId: 8, city: "杭州", introduce: "读书与甜点", birthday: "2001-10-22", credits: 900 };
  const { view, requests } = fixture(t, ProfileBio, (n) => [ok(), ok({ ...info, userId: 9 }), ok(info)][n - 1], { authorId: 8 });
  await view.load();
  assert.equal(visible(view), "");
  await view.load();
  assert.equal(visible(view), "");
  await view.load();
  assert.equal(visible(view), "杭州 读书与甜点");
  assert.equal(requests[0].url, "/api/user/info/8");
});

test("卸载本人面板后取消请求，迟到的响应不得写回", async (t) => {
  let resolve;
  const { view, requests } = fixture(t, ProfileInterests, () => new Promise((done) => { resolve = done; }));
  const loading = view.load();
  view.$destroy();
  assert.equal(requests[0].signal.aborted, true);
  resolve(ok({ interests: [{ type_id: 5, score: 1 }] }));
  await loading;
  assert.equal(view.rows.length, 0);
});
