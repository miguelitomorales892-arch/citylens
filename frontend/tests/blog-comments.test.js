import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { createApi } from "../scripts/api.js";
import { BlogComments, CommentComposer } from "../scripts/blog-comments.js";

// 用项目自带的 Vue 2 运行组件，实际走请求封装，只替换 HTTP 出口。
// 选用超过 JavaScript 安全整数范围的相邻编号，转成浮点数会错误合并两条评论。
const context = { setInterval, clearInterval };
runInNewContext(readFileSync(new URL("../vendor/vue.js", import.meta.url), "utf8"), context);
const blogId = "7733822200199821100";
const id = (offset) => String(7733822200199821000n - BigInt(offset));
function comment(offset, extra = {}) {
  return {
    id: id(offset), parent_id: 0, answer_id: 0, reply_count: 0, user_id: 25,
    nick_name: "读者", content: "推荐桂花糕", status: 0, mine: 0, liked: 0, is_liked: 0,
    ...extra,
  };
}

function fixture(t, reply, component = BlogComments, props = {}) {
  const calls = [];
  const api = createApi({
    tokenProvider: () => "reader",
    onUnauthorized() {},
    async fetchImpl(url, { method, body, signal, headers }) {
      calls.push({ url, method, signal, token: headers.authorization, body: body && JSON.parse(body) });
      return new Response(JSON.stringify(await reply(calls.length)));
    },
  });
  const Component = context.Vue.extend(component);
  const view = new Component({ propsData: { api, blogId, ...props } });
  t.after(() => view.$destroy());
  return { calls, view };
}

test("根评论和楼中楼分别按最后一条的长编号翻页，首次没有游标，加载中重复点击只发一次", async (t) => {
  const roots = Array.from({ length: 10 }, (_, i) => comment(i, { reply_count: 11 }));
  const replies = Array.from({ length: 11 }, (_, i) =>
    comment(-1 - i, { parent_id: id(0), answer_id: id(0), reply_user_id: 25 })).reverse();
  const pages = [roots, replies.slice(0, 10), replies.slice(10), [comment(10)]];
  const { view, calls } = fixture(t, (n) => ({ success: true, data: pages[n - 1] }));
  await Promise.all([view.load(view.roots), view.load(view.roots)]);
  const root = view.roots.rows[0];
  assert.equal(calls.length, 1);
  assert.equal(calls[0].token, "reader");
  assert.equal(calls[0].url, "/api/blog-comments?blogId=" + blogId + "&rootId=0");
  await view.toggleReplies(root);
  await view.load(root.replies);
  assert.equal(calls[1].url, "/api/blog-comments?blogId=" + blogId + "&rootId=" + id(0));
  assert.equal(calls[2].url, calls[1].url + "&before=" + replies[9].id);
  assert.equal(root.replies.rows.length, 11);
  assert.equal(root.replies.more, false);
  await view.load(view.roots);
  assert.equal(calls[3].url, calls[0].url + "&before=" + id(9));
  assert.equal(view.roots.rows.length, 11);
  assert.equal(view.roots.more, false);
});

test("加载失败保留原游标和已读评论，重试不重复追加，再次展开不接受之前的迟到结果", async (t) => {
  const roots = Array.from({ length: 10 }, (_, i) => comment(i, { reply_count: 1 }));
  let deliver;
  const { view, calls } = fixture(t, (n) => {
    if (n === 1) return { success: true, data: roots };
    if (n === 2) return { success: false, errorMsg: "稍后重试" };
    if (n === 3) return { success: true, data: [comment(9), comment(10)] };
    if (n === 4) return new Promise((resolve) => { deliver = resolve; });
    return { success: true, data: [] };
  });
  await view.load(view.roots);
  await view.load(view.roots);
  assert.ok(view.roots.error);
  assert.equal(view.roots.rows.length, 10);
  await view.load(view.roots);
  assert.equal(calls[1].url, calls[2].url);
  assert.equal(view.roots.rows.length, 11);
  const root = view.roots.rows[0];
  const pending = view.toggleReplies(root);
  view.toggleReplies(root);
  assert.ok(calls[3].signal.aborted);
  await view.toggleReplies(root);
  deliver({ success: true, data: [comment(-1, { parent_id: root.id })] });
  await pending;
  assert.equal(root.replies.rows.length, 0);
});

test("正常内容才允许互动，非本人不能删除，删除根评论保留占位和可展开的正常回复", async (t) => {
  const { view, calls } = fixture(t, (n) => {
    if (n === 1) return { success: true, data: [
      comment(0, { mine: 1, reply_count: 1 }), comment(1),
      comment(2, { status: 2, mine: 1, content: "此内容不应出现" }),
    ] };
    if (n === 3) return { success: true, data: [
      comment(-1, { parent_id: id(0), answer_id: id(0), reply_user_id: 25 }),
    ] };
    return { success: true };
  });
  await view.load(view.roots);
  const [mine, other, hidden] = view.roots.rows;
  assert.ok(!hidden.content);
  await view.like(hidden);
  await view.remove(other, other);
  await view.remove(mine, mine);
  assert.equal(calls.length, 1);
  mine.confirming = true;
  await Promise.all([view.remove(mine, mine), view.remove(mine, mine)]);
  assert.equal(calls[1].method, "DELETE");
  assert.equal(calls[1].url, "/api/blog-comments/" + id(0));
  assert.notEqual(mine.status, 0);
  assert.ok(!mine.content);
  assert.equal(mine.reply_count, 1);
  await view.toggleReplies(mine);
  assert.equal(mine.replies.rows[0].status, 0);
});

test("按明确状态点赞或取消，失败时保留原数字，连续点击不重复计数", async (t) => {
  const { view, calls } = fixture(t, (n) => n === 1
    ? { success: true, data: [comment(0)] }
    : { success: n !== 3, errorMsg: "更新失败" });
  await view.load(view.roots);
  const row = view.roots.rows[0];
  await Promise.all([view.like(row), view.like(row)]);
  assert.equal(calls.length, 2);
  assert.equal(calls[1].method, "PUT");
  assert.equal(calls[1].url, "/api/blog-comments/" + id(0) + "/like?active=true");
  assert.equal(row.liked, 1);
  await view.like(row);
  assert.equal(calls[2].url, "/api/blog-comments/" + id(0) + "/like?active=false");
  assert.equal(row.liked, 1);
  assert.ok(row.error);
  await view.like(row);
  assert.equal(row.liked, 0);
  assert.equal(row.is_liked, 0);
});

test("首评传零，多级回复只传直接上级，发布失败保留草稿，成功只清空一次", async (t) => {
  for (const answerId of [0, id(-1)]) {
    const { view, calls } = fixture(t, (n) => ({ success: n === 2, data: id(-2) }),
      CommentComposer, { answerId });
    const created = [];
    view.$on("posted", (value) => created.push(value));
    for (const content of ["  ", "测".repeat(256)]) {
      view.draft = content;
      await view.submit();
    }
    assert.equal(calls.length, 0);
    view.draft = "  试".padEnd(257, "评");
    await view.submit();
    assert.equal(view.draft.length, 257);
    assert.ok(view.error);
    await Promise.all([view.submit(), view.submit()]);
    assert.equal(calls.length, 2);
    assert.equal(calls[1].method, "POST");
    assert.deepEqual(calls[1].body, { blogId, answerId, content: "试".padEnd(255, "评") });
    assert.equal(view.draft, "");
    assert.deepEqual(created, [id(-2)]);
  }
});

test("第三层回复显示直接上级，删除中间回复后其下级保留，继续回复仍只刷新原根评论", async (t) => {
  const root = comment(0, { reply_count: 2 });
  const second = comment(-1, { answer_id: root.id, parent_id: root.id, mine: 1, nick_name: "小乔" });
  const third = comment(-2, { answer_id: second.id, parent_id: root.id, reply_user_id: 25 });
  const next = comment(-3, { answer_id: third.id, parent_id: root.id });
  const { view, calls } = fixture(t, (n) => ({
    success: true,
    data: [[root], [third, second], null, [next, third, { ...second, status: 3 }]][n - 1],
  }));
  await view.load(view.roots);
  const thread = view.roots.rows[0];
  await view.toggleReplies(thread);
  const [reply, mine] = thread.replies.rows;
  assert.equal(view.replyName(thread, reply), "小乔");
  mine.confirming = true;
  await view.remove(thread, mine);
  assert.equal(thread.reply_count, 1);
  assert.equal(view.replyName(thread, reply), "已隐藏的评论");
  assert.equal(reply.status, 0);
  await view.replied(thread, reply);
  assert.equal(calls[3].url, calls[1].url);
  assert.equal(thread.reply_count, 2);
  assert.equal(thread.replies.rows[0].answer_id, third.id);
  assert.equal(thread.replies.rows[2].content, "");
});

test("按 Unicode 码点限制 255 个字符，未确认发布结果时保留草稿且不自动重试", async (t) => {
  const { view, calls } = fixture(t, () => { throw new Error("offline"); }, CommentComposer);
  view.draft = "🍜".repeat(255);
  assert.equal(view.remaining, 0);
  await view.submit();
  assert.equal(calls.length, 1);
  assert.equal(view.draft, "🍜".repeat(255));
  assert.match(view.error, /暂未确认/);
  view.draft += "🍜";
  await view.submit();
  assert.equal(calls.length, 1);
});

test("离开笔记中止读取，超出 Long 上界的编号与错楼数据不进入页面", async (t) => {
  let release;
  const { view, calls } = fixture(t, (n) => {
    // 网络解析会将超出 JS 安全范围的整数读成字符串，超出 Java 正整数界限时仍必须拒绝。
    if (n === 1) return { success: true, data: [comment(0, { id: "9223372036854775808" })] };
    if (n === 2) return { success: true, data: [comment(0, { parent_id: id(2) })] };
    return new Promise((resolve) => { release = resolve; });
  });
  for (let i = 0; i < 2; i++) {
    await view.load(view.roots);
    assert.ok(view.roots.error);
    assert.equal(view.roots.rows.length, 0);
  }
  const read = view.load(view.roots);
  view.$destroy();
  assert.ok(calls[2].signal.aborted);
  release({ success: true, data: [comment(0)] });
  await read;
  assert.equal(view.roots.rows.length, 0);
});

test("热门按热度和长编号同时翻页，同分按返回顺序展示，零分游标不能丢", async (t) => {
  const roots = Array.from({ length: 10 }, (_, i) => comment(i, {
    liked: i < 2 ? 2 : 0, reply_count: i < 2 ? 1 : 0, heat: i < 2 ? 7 : 0,
  }));
  const { view, calls } = fixture(t, (n) => ({
    success: true,
    data: [roots, [comment(-1, { parent_id: id(0), answer_id: id(0) })], null, [comment(10, { heat: 0 })]][n - 1],
  }));
  await view.sortBy("hot");
  assert.equal(calls[0].url, "/api/blog-comments/hot?blogId=" + blogId);
  assert.deepEqual(Array.from(view.roots.rows, (row) => row.id), roots.map((row) => row.id));
  // 即使主列表处于热门排序，回复仍使用原有楼层接口，不传根评论的热度。
  await view.toggleReplies(view.roots.rows[0]);
  assert.equal(calls[1].url, "/api/blog-comments?blogId=" + blogId + "&rootId=" + id(0));
  // 翻页必须沿用服务端给出的末条分值，本地点赞后不能重新计算游标。
  await view.like(view.roots.rows[9]);
  await view.load(view.roots);
  assert.equal(calls[3].url, calls[0].url + "&before=" + id(9) + "&heat=0");
  assert.equal(view.roots.rows.length, 11);
});

test("热门只展示可见根评论，删除后立即离榜，最新列表仍可保留占位", async (t) => {
  const { view, calls } = fixture(t, (n) => {
    if (n === 1) return { success: true, data: [comment(0, { status: 3, heat: 0 }), comment(1, { mine: 1, heat: 0 })] };
    if (n === 2) return { success: true };
    return { success: true, data: [comment(1, { status: 3 })] };
  });
  await view.sortBy("hot");
  assert.equal(view.roots.rows.length, 1);
  const row = view.roots.rows[0];
  row.confirming = true;
  await view.remove(row, row);
  assert.equal(view.roots.rows.length, 0);
  await view.sortBy("latest");
  assert.equal(calls.at(-1).url, "/api/blog-comments?blogId=" + blogId + "&rootId=0");
  assert.equal(view.roots.rows[0].status, 3);
});

test("切换排序取消旧请求并清空游标，迟到的旧榜不能覆盖最新列表", async (t) => {
  let release;
  const { view, calls } = fixture(t, (n) => n === 1
    ? new Promise((resolve) => { release = resolve; })
    : { success: true, data: [comment(2)] });
  const hot = view.sortBy("hot");
  await view.sortBy("latest");
  assert.equal(calls[0].signal.aborted, true);
  release({ success: true, data: [comment(1, { heat: 10 })] });
  await hot;
  assert.equal(view.roots.rows[0].id, id(2));
  await view.sortBy("latest");
  assert.equal(calls.length, 2);
});
