package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Blog;
import com.citylens.entity.User;
import com.citylens.service.IBlogCommentsService;
import com.citylens.service.IBlogService;
import com.citylens.service.IFollowService;
import com.citylens.service.IInboxService;
import com.citylens.service.IUserService;
import com.citylens.utils.UserHolder;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 真实消息与业务变更共用 MySQL 事务，测试结束后回滚用户、关系、通知和收件人锁行。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
@Transactional
class InboxIntegrationTest {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private SqlSessionTemplate session;
  @Autowired private IUserService users;
  @Autowired private IBlogService blogs;
  @Autowired private IFollowService follows;
  @Autowired private IBlogCommentsService comments;
  @Autowired private IInboxService inbox;

  private long author;
  private long reader;
  private long visitor;
  private long blogId;

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    author = createUser("笔记作者");
    reader = createUser("评论读者");
    visitor = createUser("第三位用户");
    Blog blog =
        new Blog()
            .setUserId(author)
            .setShopId(1L)
            .setTitle("站内通知测试")
            .setContent("测试笔记")
            .setImages("")
            .setLiked(0)
            .setComments(0);
    assertTrue(blogs.save(blog));
    blogId = blog.getId();
  }

  private long createUser(String nickname) {
    String phone = "13" + ThreadLocalRandom.current().nextInt(100000000, 1000000000);
    User user = new User().setPhone(phone).setNickName(nickname);
    assertTrue(users.save(user));
    return user.getId();
  }

  private void login(long id) {
    UserDTO current = new UserDTO();
    current.setId(id);
    UserHolder.saveUser(current);
  }

  @AfterEach
  void logout() {
    UserHolder.removeUser();
  }

  @Test
  void realCommentsNotifyTheAuthorAndDirectRecipientEvenWhenOffline() {
    // 收件人不在线时直接产生业务事件。第三位用户回复读者，通知应送给直接上级的作者。
    logout();
    long root = publish(reader, 0, "店铺几点关门");
    long reply = publish(visitor, root, "晚上九点");
    publish(author, 0, "作者补充说明");
    session.clearCache();
    login(author);
    assertEquals(1, inbox.unread(author));
    assertComment(only(author, "COMMENT"), reader, root, 1);
    assertTrue(page(author, "REPLY", 0).isEmpty());
    assertEquals(0, inbox.unread(visitor));

    login(reader);
    Map<String, Object> message = only(reader, "REPLY");
    assertComment(message, visitor, reply, 1);
    // 删除正文后消息历史仍在，客户端需根据 available 提示内容失效，不能再跳入已删评论。
    assertTrue(comments.delete(reply, visitor).getSuccess());
    Map<String, Object> deleted = only(reader, "REPLY");
    assertEquals(message.get("id"), deleted.get("id"));
    assertComment(deleted, visitor, reply, 0);
    assertEquals(1, inbox.unread(reader));
  }

  @Test
  void realLikesAndFollowsNotifyOnlyForNewInteractions() {
    login(author);
    assertTrue(blogs.setBlogLike(blogId, true).getSuccess());
    assertEquals(0, inbox.unread(author));
    login(reader);
    for (int attempt = 0; attempt < 2; attempt++) {
      assertTrue(blogs.setBlogLike(blogId, true).getSuccess());
      assertTrue(follows.follow(author, true).getSuccess());
    }
    assertEquals(2, inbox.unread(author));
    Map<String, Object> like = only(author, "LIKE");
    assertEquals(reader, number(like, "actor_id"));
    assertEquals(blogId, number(like, "target_id"));
    assertEquals(1, number(like, "available"));
    Map<String, Object> follow = only(author, "FOLLOW");
    assertEquals(reader, number(follow, "actor_id"));
    assertEquals(reader, number(follow, "target_id"));
    assertEquals(1, number(follow, "available"));
    // 取消只是解除关系，作者不应再收到一条新的点赞或关注通知。
    assertTrue(blogs.setBlogLike(blogId, false).getSuccess());
    assertTrue(follows.follow(author, false).getSuccess());
    assertEquals(2, inbox.unread(author));
  }

  @Test
  void replayAndRepeatedReadsRespectRecipientAndKind() {
    // 同一业务事件可以通知不同的人，也可以向同一个人发不同类型的提醒，三者全相同才去重。
    String event = "interaction:" + blogId;
    for (int attempt = 0; attempt < 3; attempt++) {
      inbox.send("LIKE", event, author, reader, blogId, 0);
      inbox.send("FOLLOW", event, author, reader, reader, 0);
      inbox.send("LIKE", event, visitor, reader, blogId, 0);
    }
    assertEquals(2, inbox.unread(author));
    assertEquals(1, inbox.unread(visitor));
    long id = number(only(author, "LIKE"), "id");
    assertFalse(page(visitor, "", 0).stream().anyMatch(row -> number(row, "id") == id));
    assertFalse(inbox.read(visitor, id).getSuccess());
    assertEquals(2, inbox.unread(author));

    // 阅读请求重试、原事件再次投递均不能将已读消息恢复为未读，也不能扣掉另一封消息的未读数。
    assertTrue(inbox.read(author, id).getSuccess());
    assertTrue(inbox.read(author, id).getSuccess());
    inbox.send("LIKE", event, author, reader, blogId, 0);
    assertEquals(1, inbox.unread(author));
    assertEquals(0, number(only(author, "LIKE"), "unread"));
    assertEquals(1, number(only(author, "FOLLOW"), "unread"));
    assertEquals(1, inbox.unread(visitor));
  }

  @Test
  void historyCursorExcludesNewArrivalsAndOtherRecipients() {
    // 收件人的消息编号不连续，页边界必须使用实际的最后一条 ID，不能根据每页条数做减法。
    for (int i = 1; i <= 23; i++) {
      inbox.send("LIKE", "page:" + i, author, reader, blogId, 0);
      inbox.send("LIKE", "page:" + i, visitor, reader, blogId, 0);
    }
    List<Long> expected =
        jdbc.queryForList(
            "SELECT id FROM tb_inbox WHERE recipient_id=? ORDER BY id DESC", Long.class, author);
    assertEquals(23, expected.size());
    List<Long> first = ids(page(author, "", 0));
    assertEquals(expected.subList(0, 20), first);
    inbox.send("FOLLOW", "during-page", author, reader, reader, 0);
    List<Long> second = ids(page(author, "", first.getLast()));
    assertEquals(expected.subList(20, 23), second);
    assertTrue(page(author, "", second.getLast()).isEmpty());
    assertEquals(first, ids(page(author, "LIKE", 0)));
    assertEquals(24, inbox.unread(author));
  }

  @Test
  void systemNoticesCheckOrderOrReservationOwnershipBeforeOpening() {
    // 只验证站内信的跳转权限。使用本次事务独有的订单与失败预约，不触发支付或抢购流程。
    long order = ThreadLocalRandom.current().nextLong(6_000_000_000_000L, 7_000_000_000_000L);
    long failed = order + 1;
    jdbc.update(
        "INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,pay_value_snapshot)"
            + " VALUES(?,?,?,6,1200)",
        order,
        reader,
        order);
    jdbc.update(
        "INSERT INTO tb_seckill_reservation(order_id,voucher_id,user_id,state)"
            + " VALUES(?,?,?,'FAILED')",
        failed,
        failed,
        reader);
    for (String kind : List.of("SECKILL", "FAILED", "REFUND")) {
      long target = "FAILED".equals(kind) ? failed : order;
      inbox.send(kind, kind + target, reader, 0, target, 0);
      inbox.send(kind, kind + target, visitor, 0, target, 0);
      Map<String, Object> own = only(reader, kind);
      assertEquals(0, number(own, "actor_id"));
      assertEquals(target, number(own, "target_id"));
      assertEquals(1, number(own, "available"));
      assertEquals(0, number(only(visitor, kind), "available"));
    }
  }

  private long publish(long writer, long answer, String content) {
    Result<Long> result = comments.publish(blogId, writer, answer, content);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return result.getData();
  }

  private void assertComment(Map<String, Object> row, long actor, long source, int available) {
    assertEquals(actor, number(row, "actor_id"));
    assertEquals(blogId, number(row, "target_id"));
    assertEquals(source, number(row, "source_id"));
    assertEquals(available, number(row, "available"));
    assertEquals(1, number(row, "unread"));
    assertNotNull(row.get("created_at"));
  }

  private Map<String, Object> only(long user, String kind) {
    List<Map<String, Object>> rows = page(user, kind, 0);
    assertEquals(1, rows.size());
    assertEquals(kind, rows.getFirst().get("kind"));
    return rows.getFirst();
  }

  private List<Map<String, Object>> page(long user, String kind, long before) {
    Result<List<Map<String, Object>>> result = inbox.page(user, kind, before);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return result.getData();
  }

  private List<Long> ids(List<Map<String, Object>> rows) {
    return rows.stream().map(row -> number(row, "id")).toList();
  }

  private long number(Map<String, Object> row, String key) {
    Object value = row.get(key);
    if (value instanceof Boolean flag) {
      return flag ? 1L : 0L;
    }
    return ((Number) value).longValue();
  }
}
