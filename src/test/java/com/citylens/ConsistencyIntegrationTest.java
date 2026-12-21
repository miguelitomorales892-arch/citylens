package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Blog;
import com.citylens.entity.User;
import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.messaging.ProjectionResult;
import com.citylens.service.IBlogService;
import com.citylens.service.IBusinessProjectionService;
import com.citylens.service.IConsistencyService;
import com.citylens.service.IFollowService;
import com.citylens.service.IUserService;
import com.citylens.utils.UserHolder;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只检查本次新建的关系和笔记，每次从目标编号前一位开始且只取一行，避免改动演示数据。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
@Timeout(45)
class ConsistencyIntegrationTest {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private IUserService users;
  @Autowired private IBlogService blogs;
  @Autowired private IFollowService follows;
  @Autowired private BusinessOutboxMapper outbox;
  @Autowired private IBusinessProjectionService projection;
  @Autowired private IConsistencyService consistency;

  private Long author;
  private Long reader;
  private Long another;
  private Long blogId;

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    author = createUser();
    reader = createUser();
    another = createUser();
    Blog blog =
        new Blog()
            .setUserId(author)
            .setShopId(1L)
            .setTitle("一致性检查")
            .setContent("独立测试笔记")
            .setImages("")
            .setComments(0)
            .setLiked(0);
    assertTrue(blogs.save(blog));
    blogId = blog.getId();
    login(reader);
  }

  private Long createUser() {
    String phone = "13" + ThreadLocalRandom.current().nextInt(100000000, 1000000000);
    User user = new User().setPhone(phone).setNickName("一致性测试");
    assertTrue(users.save(user));
    return user.getId();
  }

  private void login(long id) {
    UserDTO current = new UserDTO();
    current.setId(id);
    UserHolder.saveUser(current);
  }

  @AfterEach
  void cleanUp() {
    UserHolder.removeUser();
    if (author == null) {
      return;
    }
    jdbc.update(
        "DELETE FROM tb_consistency_repair WHERE user_id IN (?,?,?)", author, reader, another);
    if (blogId != null) {
      redis.delete(List.of("blog:liked:" + blogId, "social:version:LIKE:" + blogId));
      jdbc.update("DELETE FROM tb_blog_like WHERE blog_id=?", blogId);
      jdbc.update("DELETE FROM tb_blog WHERE id=?", blogId);
    }
    if (reader != null) {
      redis.delete(List.of("follows:" + reader, "social:version:FOLLOW:" + reader));
      jdbc.update("DELETE FROM tb_follow_edge WHERE user_id=?", reader);
    }
    jdbc.update("DELETE FROM tb_business_outbox WHERE user_id IN (?,?)", reader, another);
    jdbc.update("DELETE FROM tb_social_revision WHERE user_id IN (?,?)", reader, another);
    jdbc.update("DELETE FROM tb_inbox WHERE recipient_id=?", author);
    jdbc.update("DELETE FROM tb_inbox_lock WHERE recipient_id=?", author);
    jdbc.update("DELETE FROM tb_user WHERE id IN (?,?,?)", author, reader, another);
  }

  private long scanId(String kind) {
    return jdbc.queryForObject(
        "SELECT scan_id FROM tb_social_revision WHERE kind=? AND user_id=?",
        Long.class,
        kind,
        reader);
  }

  private void project(String kind) {
    // 对真实业务产生的 Outbox 执行一次投影，模拟消费者成功提交后再标为完成，随后才人为制造故障。
    Long event =
        jdbc.queryForObject(
            "SELECT MAX(id) FROM tb_business_outbox WHERE kind=? AND user_id=?",
            Long.class,
            kind,
            reader);
    assertEquals(ProjectionResult.COMPLETE, projection.project(outbox.selectEventById(event)));
    assertEquals(1, jdbc.update("UPDATE tb_business_outbox SET state='DONE' WHERE id=?", event));
  }

  private Map<String, Object> scan(String kind, long id, boolean repair) {
    Result<Map<String, Object>> result = consistency.scan(kind, id - 1, 1, repair);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return result.getData();
  }

  private long number(Map<String, Object> row, String key) {
    return ((Number) row.get(key)).longValue();
  }

  private void verify(String kind, long id, boolean repair, int differences, int repaired) {
    Map<String, Object> result = scan(kind, id, repair);
    assertEquals(1, number(result, "checked"));
    assertEquals(id, number(result, "next"));
    assertEquals(differences, number(result, "differences"));
    assertEquals(repaired, number(result, "repaired"));
    List<?> details = (List<?>) result.get("details");
    assertEquals(differences, details.size());
    if (!details.isEmpty()) {
      Map<?, ?> detail = (Map<?, ?>) details.getFirst();
      assertEquals(repair ? "REPAIRED" : "DIFFERENCE", detail.get("state"));
    }
  }

  private int logCount(String kind) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM tb_consistency_repair WHERE kind=? AND user_id IN (?,?,?)",
        Integer.class,
        kind,
        author,
        reader,
        another);
  }

  @Test
  void detectMissingRankAndWrongScoreWithoutOverwritingTheOriginalLikeTime() {
    assertTrue(blogs.setBlogLike(blogId, true).getSuccess());
    long id = scanId("LIKE");
    // 正常的异步延迟还在 30 秒保护期内，不能把待投递的数据当成缓存故障。
    assertEquals(0, number(scan("LIKE", id, false), "checked"));
    project("LIKE");
    String key = "blog:liked:" + blogId;
    String member = reader.toString();
    Double original = redis.opsForZSet().score(key, member);
    assertTrue(original != null && original > 0);
    assertEquals(1L, redis.opsForZSet().remove(key, member));

    // 只检查时保留故障现场。正式修复使用数据库中的点赞时刻，避免把原来的赞挪到排行榜最后。
    verify("LIKE", id, false, 1, 0);
    assertNull(redis.opsForZSet().score(key, member));
    assertEquals(0, logCount("LIKE"));
    verify("LIKE", id, true, 1, 1);
    assertEquals(original, redis.opsForZSet().score(key, member));
    verify("LIKE", id, true, 0, 0);
    assertEquals(1, logCount("LIKE"));

    // 只核对成员数量无法发现排序被篡改的情况，这里只改分数，保留成员及版本。
    redis.opsForZSet().add(key, member, 1);
    verify("LIKE", id, true, 1, 1);
    assertEquals(original, redis.opsForZSet().score(key, member));
    assertEquals(2, logCount("LIKE"));
    // 修复过程没有再次触发业务操作，作者仍只收到最初的一条通知。
    verify("INBOX", author, true, 0, 0);
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_inbox WHERE recipient_id=? AND read_at IS NULL",
            Integer.class,
            author));
  }

  @Test
  void missingFollowAndCancelledFollowAreBothRepairable() {
    assertTrue(follows.follow(author, true).getSuccess());
    project("FOLLOW");
    long id = scanId("FOLLOW");
    String key = "follows:" + reader;
    String member = author.toString();
    assertTrue(redis.delete(key));
    verify("FOLLOW", id, false, 1, 0);
    assertFalse(redis.opsForSet().isMember(key, member));
    verify("FOLLOW", id, true, 1, 1);
    assertTrue(redis.opsForSet().isMember(key, member));

    // 取关后投影如果迟迟未完成，不能永久跳过。把本条任务的创建时间移到保护期之前，避免测试等待。
    assertTrue(follows.follow(author, false).getSuccess());
    assertEquals(id, scanId("FOLLOW"));
    assertEquals(
        1,
        jdbc.update(
            "UPDATE tb_business_outbox SET created_at=TIMESTAMPADD(SECOND,-60,NOW(3))"
                + " WHERE user_id=? AND kind='FOLLOW' AND state='PENDING'",
            reader));
    verify("FOLLOW", id, true, 1, 1);
    assertFalse(redis.opsForSet().isMember(key, member));
    assertEquals("2", redis.opsForHash().get("social:version:FOLLOW:" + reader, member));
    verify("FOLLOW", id, true, 0, 0);
    assertEquals(2, logCount("FOLLOW"));
  }

  @Test
  void repairKeepsHistoricalBaselineAndAuditsOnlyActualCorrections() {
    assertTrue(blogs.setBlogLike(blogId, true).getSuccess());
    // 作者旧数据有一部分点赞没有用户明细。此处模拟 7 个历史赞和 1 个新赞，正确答案应是 8。
    jdbc.update("UPDATE tb_blog SET like_baseline=7,liked=90 WHERE id=?", blogId);
    verify("BLOG", blogId, false, 1, 0);
    assertEquals(90, liked());
    assertEquals(0, logCount("BLOG"));
    verify("BLOG", blogId, true, 1, 1);
    assertEquals(8, liked());
    verify("BLOG", blogId, true, 0, 0);
    assertEquals(1, logCount("BLOG"));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_consistency_repair WHERE kind='BLOG' AND target_id=?"
                + " AND before_value='90' AND after_value='8' AND state='REPAIRED' AND attempts=1",
            Integer.class,
            blogId));
  }

  @Test
  void concurrentLikeSurvivesCountRepair() throws Exception {
    assertTrue(blogs.setBlogLike(blogId, true).getSuccess());
    jdbc.update("UPDATE tb_blog SET liked=90 WHERE id=?", blogId);
    // 同时放行两个独立线程。无论哪一方先获得笔记行锁，修复都必须在锁内重新核实明细。
    CyclicBarrier barrier = new CyclicBarrier(2);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var repair =
          pool.submit(
              () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return scan("BLOG", blogId, true);
              });
      var like =
          pool.submit(
              () -> {
                login(another);
                try {
                  barrier.await(5, TimeUnit.SECONDS);
                  return blogs.setBlogLike(blogId, true).getSuccess();
                } finally {
                  UserHolder.removeUser();
                }
              });
      assertTrue(like.get(15, TimeUnit.SECONDS));
      assertEquals(1, number(repair.get(15, TimeUnit.SECONDS), "repaired"));
    }
    assertEquals(2, liked());
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_blog_like WHERE blog_id=? AND user_id IN (?,?)",
            Integer.class,
            blogId,
            reader,
            another));
    verify("BLOG", blogId, true, 0, 0);
    assertEquals(1, logCount("BLOG"));
  }

  private int liked() {
    return jdbc.queryForObject("SELECT liked FROM tb_blog WHERE id=?", Integer.class, blogId);
  }
}
