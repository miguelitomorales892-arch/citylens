package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 使用真实点赞、回复和删除操作准备榜单，测试结束后统一回滚，保留演示笔记原有数据。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
@Transactional
class HotCommentsIntegrationTest {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private SqlSessionTemplate session;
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
            .setTitle("热门评论测试")
            .setContent("测试笔记")
            .setImages("")
            .setComments(0);
    assertTrue(blogs.save(blog));
    return blog.getId();
  }

  @Test
  void rebuildFromVisibleRootsTracksLikesRepliesAndModeration() {
    long a = publish(blogId, author, 0, "甲");
    long b = publish(blogId, author, 0, "乙");
    long c = publish(blogId, author, 0, "丙");
    long reply = publish(blogId, reader, a, "回复甲");
    long nested = publish(blogId, author, reply, "回复甲的读者");
    long outside = publish(createBlog(), author, 0, "另一篇笔记的评论");
    like(a, reader, true);
    like(b, author, true);
    like(b, reader, true);
    like(reply, author, true);
    like(outside, reader, true);
    fixTimestamp();

    // 手算根评论的得分。甲有 1 个赞、2 条可见回复，乙有 2 个赞，丙无互动。
    // 楼内回复收到的赞不计入根评论，其他笔记的评论也不能混入本榜。
    List<Map<String, Object>> first = hot(0, 0);
    assertRanking(first, List.of(b, a, c), List.of(6L, 5L, 0L));
    assertEquals(2, number(first.get(1), "reply_count"));
    assertEquals(1, number(first.get(1), "liked"));
    assertEquals("甲", first.get(1).get("content"));
    assertEquals(List.of(c, b, a), values(comments.thread(blogId, reader, 0, 0).getData(), "id"));

    // 清除当前事务的 MyBatis 一级缓存，保证再次请求时确实从持久化的评论、点赞数据重算。
    session.clearCache();
    assertRanking(hot(0, 0), List.of(b, a, c), List.of(6L, 5L, 0L));
    like(b, reader, false);
    assertRanking(hot(0, 0), List.of(a, b, c), List.of(5L, 3L, 0L));

    // 删除中间回复后，楼内剩下的可见回复仍贡献 1 分。再隐藏它，甲乙同分，较新的乙排在前面。
    assertTrue(comments.delete(reply, reader).getSuccess());
    assertRanking(hot(0, 0), List.of(a, b, c), List.of(4L, 3L, 0L));
    moderate(nested, 2);
    assertRanking(hot(0, 0), List.of(b, a, c), List.of(3L, 3L, 0L));

    // 举报、禁看、已删除的根评论均不能进榜，即使曾经排在第一。
    moderate(b, 1);
    assertRanking(hot(0, 0), List.of(a, c), List.of(3L, 0L));
    assertTrue(comments.delete(a, author).getSuccess());
    assertRanking(hot(0, 0), List.of(c), List.of(0L));
    moderate(c, 2);
    assertTrue(hot(0, 0).isEmpty());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void cursorIncludesRemainingTiesAndNewerLowerScores(boolean liked) {
    // 让 12 条根评论同分并跨页。零分也是有效的末行分数，不能把第二页误认为首页。
    List<Long> expected = new ArrayList<>();
    for (int i = 1; i <= 12; i++) {
      long id = publish(blogId, author, 0, "同分评论" + i);
      expected.addFirst(id);
      if (liked) {
        like(id, reader, true);
      }
    }
    // 有赞时最后插入的零分评论 ID 最大，却必须排在第二页末尾。只按 ID 翻页就会漏掉它。
    if (liked) {
      expected.add(publish(blogId, reader, 0, "最新但分低"));
    }
    fixTimestamp();
    List<Map<String, Object>> first = hot(0, 0);
    assertEquals(expected.subList(0, 10), values(first, "id"));
    Map<String, Object> cursor = first.getLast();
    assertEquals(liked ? 3 : 0, number(cursor, "heat"));
    List<Map<String, Object>> second = hot(number(cursor, "id"), number(cursor, "heat"));
    assertRanking(
        second,
        expected.subList(10, expected.size()),
        liked ? List.of(3L, 3L, 0L) : List.of(0L, 0L));
    Map<String, Object> end = second.getLast();
    assertTrue(hot(number(end, "id"), number(end, "heat")).isEmpty());
  }

  private void fixTimestamp() {
    // 所有楼层设为同一秒，排除真实执行速度的影响，确保排序只依赖热度与主键。
    jdbc.update(
        "UPDATE tb_blog_comments SET create_time='2025-01-02 03:04:05' WHERE blog_id=?", blogId);
    session.clearCache();
  }

  private void moderate(long id, int status) {
    // 用数据库状态变更模拟审核，直接写库后清除会话缓存，防止后续查询复用旧数据。
    assertEquals(1, jdbc.update("UPDATE tb_blog_comments SET status=? WHERE id=?", status, id));
    session.clearCache();
  }

  private long publish(long blog, long writer, long answer, String text) {
    Result<Long> result = comments.publish(blog, writer, answer, text);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return result.getData();
  }

  private void like(long id, long user, boolean active) {
    assertTrue(comments.like(id, user, active).getSuccess());
  }

  private List<Map<String, Object>> hot(long before, long heat) {
    Result<List<Map<String, Object>>> result = comments.hot(blogId, reader, before, heat);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return result.getData();
  }

  private void assertRanking(List<Map<String, Object>> rows, List<Long> ids, List<Long> scores) {
    assertEquals(ids, values(rows, "id"));
    assertEquals(scores, values(rows, "heat"));
  }

  private List<Long> values(List<Map<String, Object>> rows, String key) {
    return rows.stream().map(row -> number(row, key)).toList();
  }

  private long number(Map<String, Object> row, String key) {
    return ((Number) row.get(key)).longValue();
  }
}
