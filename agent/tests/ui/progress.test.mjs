import test from "node:test";
import assert from "node:assert/strict";
import { cp, mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { setImmediate } from "node:timers/promises";
import { resolve } from "node:path";
import { frontend, start } from "./guide-fixture.mjs";

test("满一秒才订阅同轮次，鉴权只走头，完整回答优先", async t => {
  const b = await start(t);
  await b.advance(999);
  assert.equal(b.requests.length, 1);
  await b.advance(1);
  assert.equal(b.requests.length, 2);
  const [post, stream] = b.requests;
  assert.equal(stream.url, "/api/agent/turns/" + post.body.clientTurnId + "/events");
  assert.equal(stream.method, "GET");
  assert.equal(stream.headers.Accept, "text/event-stream");
  assert.equal(stream.headers.authorization, b.token);
  assert.equal(stream.cache, "no-store");
  b.send("PLANNING", 1);
  await setImmediate();
  assert.match(b.vm.progress, /找店条件/);
  b.send("SEARCHING", 2, { text: "不应显示" });
  await setImmediate();
  assert.match(b.vm.progress, /筛选/);
  assert.doesNotMatch(b.vm.progress, /不应显示/);
  b.send("CANDIDATES", 4, { count: 9 });
  b.send("CHECKING_VOUCHERS", 4);
  b.send("CHECKING_NOTES", 2);
  b.send("CANDIDATES", 5, { count: "私有内容" });
  await setImmediate();
  assert.match(b.vm.progress, /9 家候选/);
  post.finish();
  await setImmediate();
  assert.equal(stream.signal.aborted, true);
  assert.equal(b.vm.reply, "完整结果");
  b.send("CHECKING_NOTES", 6);
  await setImmediate();
  assert.equal(b.vm.progress, "");
  assert.equal(b.vm.reply, "完整结果");
});

for (const stage of ["DONE", "DEGRADED", "INVALIDATED"]) {
  test(stage + " 先到即结束进度，不能代替完整回答或触发补查", async t => {
    const b = await start(t);
    await b.advance(1000);
    b.send("CHECKING_VOUCHERS", 1, { count: 5 });
    await setImmediate();
    assert.match(b.vm.progress, /5 家候选.*优惠券/);
    b.send(stage, 2, { text: "错误答案" });
    await b.advance(1500);
    assert.equal(b.cancelled, true);
    assert.equal(b.vm.busy, true);
    assert.equal(b.vm.progress, "");
    assert.equal(b.requests.length, 2);
    assert.equal(b.requests[0].signal.aborted, false);
    b.requests[0].finish();
    await setImmediate();
    assert.equal(b.vm.reply, "完整结果");
  });
}

for (const status of [200, 204, 401, 404, 429, 503]) {
  test("进度通道" + (status === 200 ? "断开" : status) + "后继续等原答复", async t => {
    const b = await start(t, { status });
    await b.advance(1000);
    assert.equal(b.requests.length, 2);
    if (status === 200) {
      b.send("CHECKING_NOTES", 1, { count: 9 });
      await setImmediate();
      assert.match(b.vm.progress, /9 家候选.*笔记/);
      b.disconnect();
    }
    await b.advance(3000);
    assert.equal(b.vm.logged, true);
    assert.equal(b.vm.progress, "");
    assert.equal(b.requests[0].signal.aborted, false);
    assert.equal(b.requests.length, 2);
    b.requests[0].finish();
    await setImmediate();
    assert.equal(b.vm.reply, "完整结果");
  });
}

test("完整答复在一秒内返回，定时器不会再请求进度", async t => {
  const b = await start(t);
  b.requests[0].finish();
  await setImmediate();
  await b.advance(2000);
  assert.equal(b.vm.reply, "完整结果");
  assert.equal(b.requests.length, 1);
});

test("进度脚本单独缺失也能继续提问和收答", async t => {
  const root = await mkdtemp(resolve(tmpdir(), "citylens-guide-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  await cp(resolve(frontend, "package.json"), resolve(root, "package.json"));
  await cp(resolve(frontend, "scripts"), resolve(root, "scripts"), {
    recursive: true, filter: path => !path.endsWith("progress.js"),
  });
  const b = await start(t, { root });
  await b.advance(2000);
  assert.equal(b.requests.length, 1);
  b.requests[0].finish();
  await setImmediate();
  assert.equal(b.vm.reply, "完整结果");
});

for (const options of [{ progress: false }, { progress: null }, { message: "查看我的订单" }]) {
  test("未开启进度或私有交易场景不订阅 " + JSON.stringify(options), async t => {
    const b = await start(t, options);
    await b.advance(2000);
    assert.equal(b.requests.length, 1);
  });
}

for (const mode of ["换号", "清空", "撤权", "关闭", "超时", "其他轮次"]) {
  test(mode + " 后丢弃旧流", async t => {
    const b = await start(t);
    await b.advance(1000);
    b.send("SEARCHING", 1);
    await setImmediate();
    assert.match(b.vm.progress, /筛选/);
    if (mode === "换号") b.token = "another-login";
    if (mode === "清空") b.vm.action({ type: "clear" });
    if (mode === "撤权") b.vm.action({ type: "revoke", scope: "profile" });
    if (mode === "关闭") b.vm.close();
    if (mode === "超时") await b.advance(7000);
    b.send("CHECKING_NOTES", 2, mode === "其他轮次" ? { clientTurnId: "other" } : {});
    await setImmediate();
    assert.ok(b.requests[1].signal.aborted || b.cancelled);
    assert.equal(b.vm.progress, "");
    assert.equal(b.vm.reply, "");
  });
}

test("提交断线后只对同一个编号自动补查两次，然后等本人确认", async t => {
  const b = await start(t);
  await b.advance(1000);
  assert.equal(b.requests.length, 2);
  const [post, stream] = b.requests;
  post.fail();
  await setImmediate();
  assert.equal(stream.signal.aborted, true);
  for (const delay of [450, 1200]) {
    await b.advance(delay);
    const read = b.requests.at(-1);
    assert.equal(read.method, "GET");
    assert.equal(read.url, "/api/agent/turns/" + post.body.clientTurnId);
    read.finish({ executionState: "processing" });
    await setImmediate();
  }
  await b.advance(8000);
  assert.equal(b.requests.length, 4);
  assert.equal(b.vm.busy, false);
  assert.equal(b.vm.canCheck, true);
  b.vm.check();
  assert.equal(b.requests[4].url, b.requests[2].url);
  b.requests[4].finish();
  await setImmediate();
  assert.equal(b.vm.reply, "完整结果");
});
