import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { start } from "./guide-fixture.mjs";

const entry = { id: "9007199254740995", title: "我的笔记", text: "店里有包厢。",
  version: "a".repeat(64), approved: false, eligible: true };
const list = (...items) => ({ items, more: false });

async function settings(t) {
  const page = await start(t, { message: "授权笔记" });
  page.requests[0].finish({});
  await setImmediate();
  assert.equal(page.requests.length, 1);
  page.vm.permissions();
  const probe = page.requests[1];
  assert.equal(probe.url, "/api/agent/notes?before=1");
  assert.equal(probe.method, "GET");
  assert.equal(probe.cache, "no-store");
  assert.equal(probe.redirect, "error");
  assert.equal(probe.headers.authorization, "fixture-login");
  return page;
}

async function opened(t) {
  const page = await settings(t);
  page.requests[1].finish(list());
  await setImmediate();
  assert.equal(page.vm.noteAccess, true);
  page.vm.manageNotes();
  assert.equal(page.requests[2].url, "/api/agent/notes");
  page.requests[2].finish(list(entry, { ...entry, id: "7", eligible: false, text: "电话" }));
  await setImmediate();
  return page;
}

test("助手未开通笔记授权时不展示入口，模型消息不操作授权", async t => {
  const { vm, requests } = await settings(t);
  requests[1].reject(404);
  await setImmediate();
  assert.equal(vm.noteAccess, false);
  vm.manageNotes();
  assert.equal(requests.length, 2);
  assert.equal(vm.notePage, null);
});

test("逐篇授权只提交当前定位及版本，刷新后可撤销，旧按钮失效", async t => {
  const { vm, requests } = await opened(t);
  const [first, blocked] = vm.notePage.items;
  assert.equal(blocked.text, "");
  vm.noteChange(blocked);
  vm.noteChange({ ...first });
  assert.equal(requests.length, 3);
  vm.noteChange(first);
  vm.noteChange(first);
  assert.equal(requests.length, 4);
  assert.equal(requests[3].method, "POST");
  assert.equal(requests[3].url, "/api/agent/notes");
  assert.deepEqual(requests[3].body, { id: entry.id, version: entry.version, action: "grant" });
  requests[3].finish({});
  await setImmediate();
  const approved = { ...entry, approved: true, version: "b".repeat(64) };
  requests[4].finish(list(approved));
  await setImmediate();
  vm.noteChange(first);
  assert.equal(requests.length, 5);
  vm.noteChange(vm.notePage.items[0]);
  assert.deepEqual(requests[5].body, { id: entry.id, version: approved.version, action: "revoke" });
  requests[5].reject(409);
  await setImmediate();
  assert.equal(vm.notePage.failed, true);
  assert.equal(requests.length, 6);
  vm.noteBack();
  assert.equal(vm.notePage, null);
});

test("换号后不提交，关闭面板会清除笔记且不恢复晚到结果", async t => {
  const page = await opened(t);
  const { vm, requests } = page;
  const item = vm.notePage.items[0];
  vm.noteList("7");
  assert.equal(requests[3].url, "/api/agent/notes?before=7");
  vm.noteBack();
  requests[3].finish(list(entry));
  await setImmediate();
  assert.equal(vm.notePage, null);
  page.token = "another-account";
  vm.noteChange(item);
  assert.equal(requests.length, 4);
  assert.equal(vm.noteAccess, false);
});
