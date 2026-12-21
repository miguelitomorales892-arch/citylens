package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.dto.Result;
import com.citylens.entity.Blog;
import com.citylens.entity.User;
import com.citylens.service.IBlogCommentsService;
import com.citylens.service.IBlogService;
import com.citylens.service.IUserService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 通过真实服务和 MySQL 验证评论关系，测试事务结束时一起回滚用户、笔记、评论和点赞。 */
@SpringBootTest(
    properties = {
      "citylens.reliability.scheduling-enabled=false",
      "citylens.comments.blocked-words=测试禁用词,另一禁用词"
    })
@Transactional
class CommentsIntegrationTest {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private IUserService users;
  @Autowired private IBlogService blogs;
  @Autowired private IBlogCommentsService comments;

  private long author;
  private long reader;
  private long blogId;

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    author = createUser("笔记作者");
    reader = createUser("评论读者");
    blogId = createBlog();
  }

  private long createUser(String nickname) {
    String phone = "13" + ThreadLocalRandom.current().nextInt(100000000, 1000000000);
    User user = new User().setPhone(phone).setNickName(nickname);
    assertTrue(users.save(user));
    return user.getId();
  }

  private long createBlog() {
    Blog blog =
        new Blog()
            .setUserId(author)
            .setShopId(1L)
            .setTitle("评论关系测试")
            .setContent("测试笔记")
            .setImages("")
            .setComments(0);
    assertTrue(blogs.save(blog));
    return blog.getId();
  }

  @Test
  void nestedRepliesKeepContextAfterMiddleCommentIsDeleted() {
    long root = publish(reader, 0, "可以预约吗");
    long first = publish(author, root, "可以");
    long middle = publish(reader, first, "请帮我预留座位");
    long last = publish(author, middle, "请联系门店");

    // 同一楼内按 ID 倒序展开。根 ID 始终一致，直接父 ID 和接收回复的用户则随楼层变化。
    Map<String, Object> head = thread(reader, 0, 0).getFirst();
    assertEquals(root, number(head, "id"));
    assertEquals(0, number(head, "parent_id"));
    assertEquals(0, number(head, "answer_id"));
    assertEquals(3, number(head, "reply_count"));
    assertEquals("评论读者", head.get("nick_name"));
    assertNotNull(head.get("create_time"));
    List<Map<String, Object>> replies = thread(reader, root, 0);
    assertEquals(List.of(last, middle, first), ids(replies));
    assertReply(replies.get(0), root, middle, reader, author);
    assertReply(replies.get(1), root, first, author, reader);
    assertReply(replies.get(2), root, root, reader, author);
    assertEquals(1, number(replies.get(1), "mine"));
    assertEquals(0, number(replies.get(0), "mine"));
    assertEquals(1, number(replies.get(2), "reply_count"));

    // 即使是笔记作者也不能冒充评论作者删除。跨笔记回复若被允许，会把两棵讨论树错误连接。
    assertFalse(comments.publish(createBlog(), reader, first, "跨笔记回复").getSuccess());
    assertFalse(comments.delete(middle, author).getSuccess());
    assertEquals("请帮我预留座位", thread(reader, root, 0).get(1).get("content"));
    assertTrue(comments.delete(middle, reader).getSuccess());
    assertFalse(comments.delete(middle, reader).getSuccess());
    List<Map<String, Object>> after = thread(reader, root, 0);
    assertEquals(List.of(last, middle, first), ids(after));
    assertEquals(3, number(after.get(1), "status"));
    assertEquals("", after.get(1).get("content"));
    // 根楼统计全部可见回复，而普通楼层只统计直接回复。重复删除同一楼层只能扣减一次。
    assertEquals(2, number(thread(reader, 0, 0).getFirst(), "reply_count"));
    assertEquals(0, number(after.get(2), "reply_count"));
    assertEquals(
        3, jdbc.queryForObject("SELECT comments FROM tb_blog WHERE id=?", Integer.class, blogId));
    assertReply(after.getFirst(), root, middle, reader, author);
    assertFalse(comments.like(middle, author, true).getSuccess());
    assertFalse(comments.publish(blogId, author, middle, "继续回复").getSuccess());
    assertEquals(
        3,
        jdbc.queryForObject(
            "SELECT status FROM tb_blog_comments WHERE id=?", Integer.class, middle));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void cursorDoesNotLoseRowsSharingTheSameTimestamp(boolean replies) {
    long root = replies ? publish(author, 0, "展开本楼") : 0;
    List<Long> expected = new ArrayList<>();
    for (int i = 1; i <= 13; i++) {
      expected.addFirst(publish(reader, root, "第" + i + "条评论"));
    }
    // 固定所有时间，避免测试恰好跨秒而掩盖只使用时间游标的问题。第 10 条与第 11 条必须分属两页。
    jdbc.update(
        "UPDATE tb_blog_comments SET create_time='2025-01-02 03:04:05' WHERE blog_id=?", blogId);
    List<Long> first = ids(thread(reader, root, 0));
    assertEquals(expected.subList(0, 10), first);

    // 两次翻页之间插入新楼层，下一页只能从上一页末尾继续，不能重复第 10 条或挤掉原第 13 条。
    long added = publish(author, root, "翻页期间的新评论");
    List<Long> second = ids(thread(reader, root, first.getLast()));
    assertEquals(expected.subList(10, 13), second);
    assertTrue(thread(reader, root, second.getLast()).isEmpty());
    assertEquals(added, number(thread(reader, root, 0).getFirst(), "id"));
  }

  @Test
  void likesAreIdempotentAndPersonalized() {
    long root = publish(author, 0, "欢迎交流");
    long reply = publish(reader, root, "有停车位吗");
    // 同一账号重复请求只产生一条明细，另一账号看到相同总数，但自己的点赞标记仍为否。
    for (boolean active : List.of(true, false, true)) {
      assertTrue(comments.like(reply, author, active).getSuccess());
      assertTrue(comments.like(reply, author, active).getSuccess());
      int expected = active ? 1 : 0;
      assertEquals(
          expected,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_comment_like WHERE comment_id=? AND user_id=?",
              Integer.class,
              reply,
              author));
      Map<String, Object> mine = thread(author, root, 0).getFirst();
      Map<String, Object> other = thread(reader, root, 0).getFirst();
      assertEquals(expected, number(mine, "liked"));
      assertEquals(expected, number(mine, "is_liked"));
      assertEquals(expected, number(other, "liked"));
      assertEquals(0, number(other, "is_liked"));
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void hiddenCommentsExposeNoOriginalContentAndRejectInteractions(int status) {
    assertFalse(comments.publish(blogId, reader, 0, "   ").getSuccess());
    assertFalse(comments.publish(blogId, reader, 0, "文".repeat(256)).getSuccess());
    assertFalse(comments.publish(blogId, reader, 0, "包含另一禁用词").getSuccess());
    long id = publish(reader, 0, "文".repeat(255));
    // 用历史表中已有的举报、禁止查看两种状态模拟审核结果。普通读者不能绕过页面直接发起互动。
    jdbc.update("UPDATE tb_blog_comments SET status=? WHERE id=?", status, id);
    List<Map<String, Object>> rows = thread(author, 0, 0);
    assertEquals(List.of(id), ids(rows));
    assertEquals(status, number(rows.getFirst(), "status"));
    assertEquals("", rows.getFirst().get("content"));
    assertFalse(comments.like(id, author, true).getSuccess());
    assertFalse(comments.publish(blogId, author, id, "回复").getSuccess());
  }

  private long publish(long user, long answerId, String content) {
    Result<Long> result = comments.publish(blogId, user, answerId, content);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return result.getData();
  }

  private List<Map<String, Object>> thread(long user, long rootId, long before) {
    Result<List<Map<String, Object>>> result = comments.thread(blogId, user, rootId, before);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return result.getData();
  }

  private void assertReply(
      Map<String, Object> row, long root, long directParent, long recipient, long writer) {
    assertEquals(root, number(row, "parent_id"));
    assertEquals(directParent, number(row, "answer_id"));
    assertEquals(recipient, number(row, "reply_user_id"));
    assertEquals(writer, number(row, "user_id"));
  }

  private List<Long> ids(List<Map<String, Object>> rows) {
    return rows.stream().map(row -> number(row, "id")).toList();
  }

  private long number(Map<String, Object> row, String key) {
    // MySQL 驱动可能把布尔表达式映射成 Boolean，其余数值还可能因为无符号列而映射成 BigInteger。
    Object value = row.get(key);
    assertNotNull(value, key);
    if (value instanceof Boolean flag) {
      return flag ? 1L : 0L;
    }
    return ((Number) value).longValue();
  }
}
