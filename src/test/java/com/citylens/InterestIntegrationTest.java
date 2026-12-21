package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.analytics.BehaviorEvent;
import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Blog;
import com.citylens.entity.Shop;
import com.citylens.service.IBehaviorAggregationService;
import com.citylens.service.IBlogService;
import com.citylens.service.IInterestService;
import com.citylens.service.IShopService;
import com.citylens.utils.UserHolder;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 画像基于真实事件明细和店铺品类计算。测试事务结束时一起回滚事件、关系和兴趣数据。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
@Transactional
class InterestIntegrationTest {
  private static final long AS_OF = Instant.parse("2025-06-01T08:00:00Z").toEpochMilli();
  private static final long DAY = Duration.ofDays(1).toMillis();

  @Autowired private JdbcTemplate jdbc;
  @Autowired private SqlSessionTemplate session;
  @Autowired private IShopService shops;
  @Autowired private IBlogService blogs;
  @Autowired private IBehaviorAggregationService aggregation;
  @Autowired private IInterestService interests;

  private final long alice = ThreadLocalRandom.current().nextLong(830000000000L, 890000000000L);
  private final long bob = alice + 1;
  private long first;
  private long second;

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    first = shop(1);
    second = shop(2);
  }

  private long shop(long type) {
    Shop shop =
        new Shop()
            .setTypeId(type)
            .setName("画像测试店铺")
            .setImages("")
            .setAddress("测试地址")
            .setX(121.0)
            .setY(31.0)
            .setSold(0)
            .setComments(0)
            .setScore(45);
    assertTrue(shops.save(shop));
    return shop.getId();
  }

  @Test
  void differentUsersHaveIndependentPreferencesAndDuplicateMessagesAddNoWeight() {
    // 甲偏好第一类，乙偏好第二类。使用不同事件编号区分真实的第二次浏览与消息重放。
    BehaviorEvent visit = event(alice, first, "SHOP", "VISIT", first, AS_OF);
    aggregation.accept(visit);
    event(alice, first, "BLOG", "COMMENT", 11, AS_OF);
    event(alice, second, "SHOP", "VISIT", second, AS_OF);
    event(bob, second, "SHOP", "VISIT", second, AS_OF);
    event(bob, second, "SHOP", "VISIT", second, AS_OF);
    event(bob, first, "SHOP", "VISIT", first, AS_OF);
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_interest_signal WHERE event_id=?",
            Integer.class,
            visit.getEventId()));

    List<?> a = profile(alice, AS_OF);
    assertEquals(2, a.size());
    assertInterest(a.getFirst(), 1, 4, 2);
    assertInterest(a.getLast(), 2, 1, 1);
    List<?> b = profile(bob, AS_OF);
    assertEquals(2, b.size());
    assertInterest(b.getFirst(), 2, 2, 2);
    assertInterest(b.getLast(), 1, 1, 1);
  }

  @Test
  void rebuildingFromOriginalEventsRestoresMissingSignalExactlyOnce() {
    BehaviorEvent visit = event(alice, first, "SHOP", "VISIT", first, AS_OF);
    List<?> expected = read(alice, AS_OF, false);
    assertInterest(expected.getFirst(), 1, 1, 1);
    // 只移除兴趣明细，保留原始事实。清理会话一级缓存，确保下一次增量查询能观察到缺口。
    assertEquals(
        1, jdbc.update("DELETE FROM tb_interest_signal WHERE event_id=?", visit.getEventId()));
    session.clearCache();
    assertTrue(read(alice, AS_OF, false).isEmpty());
    assertEquals(expected, read(alice, AS_OF, true));
    assertEquals(expected, profile(alice, AS_OF));
  }

  @Test
  void twoHalfLivesShiftTheLeadingCategoryAndTiesUseAscendingTypeId() {
    long earlier = AS_OF - 28 * DAY;
    event(alice, first, "ORDINARY", "PAID", 21, earlier);
    event(alice, second, "BLOG", "COMMENT", 22, AS_OF);
    // 截止时刻之后的评论不能提前出现。过了两个半衰期，旧付款的 5 分降到 1.25，低于新评论的 3 分。
    List<?> old = profile(alice, earlier);
    assertEquals(1, old.size());
    assertInterest(old.getFirst(), 1, 5, 1);
    List<?> recent = profile(alice, AS_OF);
    assertEquals(2, recent.size());
    assertInterest(recent.getFirst(), 2, 3, 1);
    assertInterest(recent.getLast(), 1, 1.25, 1);

    // 刻意先写编号大的品类，保证并列排名由品类编号决定，不能受写入顺序影响。
    event(bob, second, "SHOP", "VISIT", second, AS_OF);
    event(bob, first, "SHOP", "VISIT", first, AS_OF);
    List<?> tied = profile(bob, AS_OF);
    assertEquals(2, tied.size());
    assertInterest(tied.getFirst(), 1, 1, 1);
    assertInterest(tied.getLast(), 2, 1, 1);
  }

  @Test
  void refundRemovesOnlyTheMatchingTransactionAndKeepsOtherOrders() {
    // 订单 31 已核销，抢购、建单、付款、核销合计 2+3+5+6=16。订单 32 另外贡献 3+5=8。
    event(alice, first, "SECKILL", "CLAIM", 31, AS_OF);
    event(alice, first, "SECKILL", "ORDER", 31, AS_OF);
    event(alice, first, "SECKILL", "PAID", 31, AS_OF);
    event(alice, first, "ORDER", "USE", 31, AS_OF);
    event(alice, first, "ORDINARY", "ORDER", 32, AS_OF);
    event(alice, first, "ORDINARY", "PAID", 32, AS_OF);
    assertInterest(profile(alice, AS_OF).getFirst(), 1, 24, 6);
    // 退款消除本单交易贡献，不能把同一店铺其他订单的证据清空。重放退款也不能重复扣分。
    BehaviorEvent refund = event(alice, first, "ORDER", "REFUND", 32, AS_OF);
    aggregation.accept(refund);
    List<?> after = profile(alice, AS_OF);
    assertEquals(1, after.size());
    assertInterest(after.getFirst(), 1, 16, 4);
  }

  @Test
  void cancellingARealBlogLikeWithdrawsItsSignal() {
    Blog blog =
        new Blog()
            .setUserId(bob)
            .setShopId(first)
            .setTitle("笔记点赞")
            .setImages("")
            .setContent("测试")
            .setLiked(0);
    assertTrue(blogs.save(blog));
    UserDTO user = new UserDTO();
    user.setId(alice);
    UserHolder.saveUser(user);
    try {
      // 分析事件只记录当时发生的点赞，当前关系必须以业务表为准。取消后保留事件也不能继续加分。
      assertTrue(blogs.setBlogLike(blog.getId(), true).getSuccess());
      event(alice, first, "BLOG", "LIKE", blog.getId(), AS_OF);
      assertInterest(profile(alice, AS_OF).getFirst(), 1, 2, 1);
      assertTrue(blogs.setBlogLike(blog.getId(), false).getSuccess());
      assertTrue(profile(alice, AS_OF).isEmpty());
      // 再次点赞会有一条新的事件，但同一条笔记只有一个有效赞，不能把上一次的赞也算回来。
      assertTrue(blogs.setBlogLike(blog.getId(), true).getSuccess());
      event(alice, first, "BLOG", "LIKE", blog.getId(), AS_OF);
      assertInterest(profile(alice, AS_OF).getFirst(), 1, 2, 1);
    } finally {
      UserHolder.removeUser();
    }
  }

  @Test
  void coldStartIgnoresAnonymousMissingShopAndExpiredHistory() {
    assertTrue(profile(alice, AS_OF).isEmpty());
    // 浏览器标识没有登录身份，失效门店缺少品类，超出窗口的旧事件也不能凭空产生偏好。
    aggregation.accept(
        BehaviorEvent.current(
            UUID.randomUUID().toString(),
            first,
            null,
            "VISIT",
            AS_OF,
            "SHOP",
            first,
            "a".repeat(32)));
    event(alice, alice, "SHOP", "VISIT", alice, AS_OF);
    event(alice, first, "SHOP", "VISIT", first, AS_OF - 91 * DAY);
    assertTrue(profile(alice, AS_OF).isEmpty());
  }

  private BehaviorEvent event(
      long user, long shop, String source, String action, long object, long time) {
    BehaviorEvent event =
        BehaviorEvent.current(
            UUID.randomUUID().toString(), shop, user, action, time, source, object, null);
    aggregation.accept(event);
    return event;
  }

  private List<?> profile(long user, long asOf) {
    // 对相同用户和相同截止时间做两次计算，逐项比较来源事件重建与增量结果，避免时间自然流逝造成误差。
    List<?> incremental = read(user, asOf, false);
    assertEquals(incremental, read(user, asOf, true));
    return incremental;
  }

  private List<?> read(long user, long asOf, boolean rebuild) {
    Result<Map<String, Object>> result = interests.profile(user, asOf, rebuild);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    Map<String, Object> data = result.getData();
    assertEquals(1, ((Number) data.get("version")).intValue());
    assertEquals(asOf, ((Number) data.get("as_of_ms")).longValue());
    return (List<?>) data.get("interests");
  }

  private void assertInterest(Object item, long type, double score, long count) {
    Map<?, ?> row = (Map<?, ?>) item;
    assertEquals(type, ((Number) row.get("type_id")).longValue());
    assertEquals(score, ((Number) row.get("score")).doubleValue(), 0.000001);
    assertEquals(count, ((Number) row.get("count")).longValue());
  }
}
