package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.dto.UserDTO;
import com.citylens.entity.Blog;
import com.citylens.entity.BusinessOutboxTask;
import com.citylens.entity.User;
import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.messaging.ProjectionResult;
import com.citylens.reliability.RedisScripts;
import com.citylens.service.IBlogService;
import com.citylens.service.IBusinessProjectionService;
import com.citylens.service.IFollowService;
import com.citylens.service.IUserService;
import com.citylens.utils.UserHolder;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 关闭定时调度，手动控制真实 Outbox 记录的投递顺序，验证 MySQL 和 Redis 最终一致。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
class SocialProjectionIntegrationTest {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private IUserService users;
  @Autowired private IBlogService blogs;
  @Autowired private IFollowService follows;
  @Autowired private BusinessOutboxMapper outbox;
  @Autowired private IBusinessProjectionService projection;

  private Long actor;
  private Long author;
  private Long blogId;

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    // 使用数据库分配的新用户 ID，避免清理关系和缓存时影响已有的演示账号。
    actor = createUser();
    author = createUser();
    UserDTO current = new UserDTO();
    current.setId(actor);
    UserHolder.saveUser(current);
  }

  private Long createUser() {
    String phone = "13" + ThreadLocalRandom.current().nextInt(100000000, 1000000000);
    User user = new User().setPhone(phone).setNickName("关系投影测试");
    assertTrue(users.save(user));
    return user.getId();
  }

  @AfterEach
  void cleanUp() {
    UserHolder.removeUser();
    if (actor != null) {
      jdbc.update("DELETE FROM tb_business_outbox WHERE user_id=?", actor);
      jdbc.update("DELETE FROM tb_social_revision WHERE user_id=?", actor);
      jdbc.update("DELETE FROM tb_follow_edge WHERE user_id=? AND follow_user_id=?", actor, author);
      redis.delete(List.of("follows:" + actor, "social:version:FOLLOW:" + actor));
    }
    if (blogId != null) {
      jdbc.update("DELETE FROM tb_blog_like WHERE blog_id=? AND user_id=?", blogId, actor);
      jdbc.update("DELETE FROM tb_blog WHERE id=?", blogId);
      redis.delete(List.of("blog:liked:" + blogId, "social:version:LIKE:" + blogId));
    }
    if (actor != null) {
      // 测试作者是本用例独立新建的用户，连同互动生成的消息和串行锁一起清理。
      jdbc.update("DELETE FROM tb_inbox WHERE recipient_id=?", author);
      jdbc.update("DELETE FROM tb_inbox_lock WHERE recipient_id=?", author);
      jdbc.update("DELETE FROM tb_user WHERE id IN (?,?)", actor, author);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"LIKE", "FOLLOW"})
  void outOfOrderReplayPreservesLatestRelationAndCancellation(String kind) {
    boolean like = "LIKE".equals(kind);
    if (like) {
      // 直接创建空白笔记，避免发布笔记的 Feed 事件干扰本用例的消息计数。
      Blog blog =
          new Blog()
              .setUserId(author)
              .setShopId(1L)
              .setTitle("点赞测试")
              .setContent("乱序重放")
              .setImages("")
              .setLiked(0);
      assertTrue(blogs.save(blog));
      blogId = blog.getId();
    }
    long target = like ? blogId : author;
    long owner = like ? target : actor;
    String member = Long.toString(like ? actor : target);
    String key = (like ? "blog:liked:" : "follows:") + owner;
    String versions = "social:version:" + kind + ":" + owner;

    // 同一次提交因网络超时重试时，既不能多记一个赞，也不能额外推进版本或写入消息。
    change(kind, target, true, 1);
    change(kind, target, true, 1);
    change(kind, target, false, 2);
    change(kind, target, true, 3);
    List<BusinessOutboxTask> events = events(kind, target);
    assertEquals(3, events.size());

    // 先收到第 1、3 条，再收到迟到的取消消息，最后整组重放。每一步都应读取最新提交的事实。
    for (int index : List.of(0, 2, 1, 0, 2, 1)) {
      assertEquals(ProjectionResult.COMPLETE, projection.project(events.get(index)));
      assertProjection(like, key, versions, member, true, "3");
    }

    // 数据键和版本键可能分别淘汰。只删数据键，验证同版本重放可以补回成员及原始点赞时间。
    assertTrue(redis.delete(key));
    assertEquals(ProjectionResult.COMPLETE, projection.project(events.get(2)));
    assertProjection(like, key, versions, member, true, "3");

    change(kind, target, false, 4);
    List<BusinessOutboxTask> cancelled = events(kind, target);
    assertEquals(4, cancelled.size());
    assertEquals(ProjectionResult.COMPLETE, projection.project(cancelled.get(3)));
    assertEquals(ProjectionResult.COMPLETE, projection.project(events.get(2)));
    assertProjection(like, key, versions, member, false, "4");

    // 普通重放会重新读库。再模拟一个已读到第 3 版、直到取消后才写 Redis 的慢线程，
    // 直接提交旧快照以覆盖 Lua 的版本比较分支，检查取消后保留的版本能否阻止成员复活。
    assertEquals(
        0L,
        redis.execute(
            RedisScripts.number("social-projection.lua"),
            List.of(key, versions),
            member,
            "3",
            "1",
            "123",
            kind));
    assertProjection(like, key, versions, member, false, "4");
  }

  private List<BusinessOutboxTask> events(String kind, long target) {
    return jdbc
        .queryForList(
            "SELECT id FROM tb_business_outbox WHERE kind=? AND user_id=? AND aggregate_id=?"
                + " ORDER BY id",
            Long.class,
            kind,
            actor,
            target)
        .stream()
        .map(outbox::selectEventById)
        .toList();
  }

  private void change(String kind, long target, boolean active, int revision) {
    boolean like = "LIKE".equals(kind);
    assertTrue(
        (like ? blogs.setBlogLike(target, active) : follows.follow(target, active)).getSuccess());
    // 关系可以物理删除，但取消的版本仍应留在数据库中，下一次重新操作必须接续递增。
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_social_revision WHERE kind=? AND user_id=? AND target_id=?"
                + " AND revision=? AND active=?",
            Integer.class,
            kind,
            actor,
            target,
            revision,
            active));
    String sql =
        like
            ? "SELECT COUNT(*) FROM tb_blog_like WHERE user_id=? AND blog_id=?"
            : "SELECT COUNT(*) FROM tb_follow_edge WHERE user_id=? AND follow_user_id=?";
    assertEquals(active ? 1 : 0, jdbc.queryForObject(sql, Integer.class, actor, target));
    if (like) {
      assertEquals(
          active ? 1 : 0,
          jdbc.queryForObject("SELECT liked FROM tb_blog WHERE id=?", Integer.class, target));
    }
  }

  private void assertProjection(
      boolean like, String key, String versions, String member, boolean active, String revision) {
    assertEquals(revision, redis.opsForHash().get(versions, member));
    if (like) {
      Double score =
          active
              ? jdbc.queryForObject(
                  "SELECT UNIX_TIMESTAMP(created_at)*1000 FROM tb_blog_like"
                      + " WHERE user_id=? AND blog_id=?",
                  Double.class,
                  actor,
                  blogId)
              : null;
      assertEquals(score, redis.opsForZSet().score(key, member));
    } else {
      assertEquals(active, redis.opsForSet().isMember(key, member));
    }
  }
}
