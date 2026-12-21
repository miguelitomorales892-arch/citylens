package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.analytics.BehaviorEvent;
import com.citylens.dto.Result;
import com.citylens.service.IActivityService;
import com.citylens.service.IBehaviorAggregationService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 通过真实聚合入口写入固定时间样本，所有明细和分钟统计在测试结束时一起回滚。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
@Transactional
class ActivityIntegrationTest {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final LocalDate FIRST = LocalDate.of(2024, 10, 1);
  private static final LocalDate SECOND = FIRST.plusDays(1);
  private static final long BEGIN = FIRST.atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
  private static final long MIDNIGHT = SECOND.atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
  private static final long END =
      SECOND.plusDays(1).atStartOfDay(SHANGHAI).toInstant().toEpochMilli();

  @Autowired private JdbcTemplate jdbc;
  @Autowired private IBehaviorAggregationService aggregation;
  @Autowired private IActivityService activity;

  // 使用独立的店铺和订单编号，避免与其他测试写入的真实业务事件关联。
  private final long shop = ThreadLocalRandom.current().nextLong(820000000000L, 890000000000L);

  @BeforeEach
  void guard() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
  }

  @Test
  void visitsAndInteractionsKeepSeparateVisitorAccountAndSiteScopes() {
    long previousFollows = number(report(0, FIRST, FIRST), "follows");
    // 同一浏览器匿名刷新两次，登录账号 101 也刷新两次，账号 202 访问一次。合计 5 PV。
    String browser = "0731528789abcdef0731528789abcdef";
    BehaviorEvent first = event(shop, null, "SHOP", "VISIT", shop, BEGIN, browser);
    aggregation.accept(first);
    event(shop, null, "SHOP", "VISIT", shop, BEGIN + 1, browser);
    event(shop, 101L, "SHOP", "VISIT", shop, BEGIN + 2, null);
    event(shop, 101L, "SHOP", "VISIT", shop, BEGIN + 3, null);
    event(shop, 202L, "SHOP", "VISIT", shop, BEGIN + 4, null);
    event(shop, 101L, "BLOG", "LIKE", shop + 1, BEGIN + 5, null);
    event(shop, 303L, "BLOG", "COMMENT", shop + 2, BEGIN + 6, null);
    event(shop, 202L, "SECKILL", "CLAIM", shop + 3, BEGIN + 7, null);
    event(0, 404L, "USER", "FOLLOW", 101, BEGIN + 8, null);
    // 另一店的访问及次日零点的访问均不能计入本店当天的统计。
    event(shop + 10, 505L, "SHOP", "VISIT", shop + 10, BEGIN + 9, null);
    event(shop, 606L, "SHOP", "VISIT", shop, MIDNIGHT, null);

    Map<String, Object> day = report(shop, FIRST, FIRST);
    assertEquals(5, number(day, "pv"));
    assertEquals(1, number(day, "anonymous_uv"));
    assertEquals(2, number(day, "logged_uv"));
    // 303 只参与评论，应计入活跃人数。404 关注的是用户，不能把关注归给某一家店铺。
    assertEquals(3, number(day, "active_users"));
    assertEquals(1, number(day, "likes"));
    assertEquals(1, number(day, "comments"));
    assertEquals(1, number(day, "claims"));
    assertEquals(0, number(day, "follows"));
    assertEquals(previousFollows + 1, number(report(0, FIRST, FIRST), "follows"));
    assertEquals(0, number(day, "orders"));
    assertNull(day.get("payment_rate"));
    assertNull(day.get("use_rate"));
  }

  @Test
  void lateCrossDayPaymentAndRefundRecomputeOnlyTheMatchingOrders() {
    long old = shop + 1;
    long used = shop + 2;
    long refunded = shop + 3;
    long outside = shop + 4;
    long pending = shop + 5;
    // 窗口开始前 1 毫秒创建的旧订单在窗口内付款。计入付款次数，但不参与本批新订单的转化率。
    event(shop, 303L, "ORDINARY", "ORDER", old, BEGIN - 1, null);
    event(shop, 303L, "ORDINARY", "PAID", old, BEGIN + 1, null);
    event(shop, 101L, "ORDINARY", "ORDER", used, BEGIN, null);
    event(shop, 101L, "ORDINARY", "PAID", used, BEGIN + 2, null);
    event(shop, 101L, "ORDER", "USE", used, BEGIN + 3, null);
    event(shop, 202L, "SECKILL", "ORDER", refunded, MIDNIGHT - 1, null);
    event(shop, 303L, "ORDINARY", "ORDER", outside, BEGIN + 4, null);
    event(shop, 303L, "ORDINARY", "ORDER", pending, BEGIN + 5, null);
    // 结束日之后的零点付款必须排除。即使今天已经知道结果，也不能改写当时的报表。
    event(shop, 303L, "ORDINARY", "PAID", outside, END, null);
    Map<String, Object> before = report(shop, FIRST, SECOND);
    assertEquals(4, number(before, "orders"));
    assertEquals(2, number(before, "payments"));
    assertEquals(1, number(before, "paid_orders"));
    assertEquals(0.25, rate(before, "payment_rate"), 0.000001);

    // 先到达退款通知，再补投次日零点的付款。以业务发生时间归属，重复回放不再多加一次。
    BehaviorEvent refund = event(shop, 202L, "ORDER", "REFUND", refunded, END - 1, null);
    BehaviorEvent paid = event(shop, 202L, "SECKILL", "PAID", refunded, MIDNIGHT, null);
    aggregation.accept(paid);
    aggregation.accept(refund);
    Map<String, Object> full = report(shop, FIRST, SECOND);
    assertEquals(4, number(full, "orders"));
    assertEquals(3, number(full, "payments"));
    assertEquals(1, number(full, "uses"));
    assertEquals(1, number(full, "refunds"));
    // 四笔新单里两笔付款，其中一笔核销、另一笔退款。退款不能抹去曾经发生的付款事实。
    assertEquals(4, number(full, "tracked_orders"));
    assertEquals(2, number(full, "paid_orders"));
    assertEquals(1, number(full, "used_orders"));
    assertEquals(1, number(full, "refunded_orders"));
    assertEquals(0.5, rate(full, "payment_rate"), 0.000001);
    assertEquals(0.5, rate(full, "use_rate"), 0.000001);

    Map<String, Object> firstDay = report(shop, FIRST, FIRST);
    assertEquals(1, number(firstDay, "paid_orders"));
    assertEquals(0, number(firstDay, "refunded_orders"));
    assertEquals(1.0, rate(firstDay, "use_rate"), 0.000001);
    Map<String, Object> secondDay = report(shop, SECOND, SECOND);
    assertEquals(1, number(secondDay, "payments"));
    assertEquals(1, number(secondDay, "refunds"));
    assertEquals(0, number(secondDay, "tracked_orders"));
    assertEquals(0, number(secondDay, "paid_orders"));
    assertNull(secondDay.get("payment_rate"));
    assertNull(secondDay.get("use_rate"));
  }

  @Test
  void conversionsMatchTheSameShopBuyerAndReservationInChronologicalOrder() {
    // 两位访客中，第一位先访问再下两单，只能计一个转化用户。第二位在本店先买后看，访问后只在别店下单。
    long previous = number(report(0, FIRST, FIRST), "converted_users");
    long buyer = shop + 20;
    long other = shop + 21;
    event(shop, buyer, "SHOP", "VISIT", shop, BEGIN, null);
    event(shop, buyer, "SECKILL", "CLAIM", shop + 1, BEGIN + 1, null);
    event(shop, buyer, "SECKILL", "ORDER", shop + 1, BEGIN + 2, null);
    event(shop, buyer, "ORDINARY", "ORDER", shop + 2, BEGIN + 3, null);
    event(shop, other, "SECKILL", "CLAIM", shop + 3, BEGIN + 4, null);
    event(shop, other, "SECKILL", "ORDER", shop + 4, BEGIN + 5, null);
    event(shop, other, "SHOP", "VISIT", shop, BEGIN + 6, null);
    event(shop + 10, other, "ORDINARY", "ORDER", shop + 5, BEGIN + 7, null);
    Map<String, Object> result = report(shop, FIRST, FIRST);
    assertEquals(2, number(result, "logged_uv"));
    assertEquals(1, number(result, "converted_users"));
    assertEquals(0.5, rate(result, "visit_order_rate"), 0.000001);
    assertEquals(previous + 1, number(report(0, FIRST, FIRST), "converted_users"));
    // 两次抢购只有第一次订单号一致，第二人即使成功建了别的订单也不能算这次抢购转化。
    assertEquals(2, number(result, "claims"));
    assertEquals(1, number(result, "claim_orders"));
    assertEquals(0.5, rate(result, "claim_order_rate"), 0.000001);
  }

  @Test
  void noPaymentsMeansZeroPaymentRateButUndefinedUseRate() {
    // 有订单但没有付款，付款率是 0/1，核销率是 0/0。前者为零，后者需留给页面展示暂无数据。
    event(shop, 101L, "ORDINARY", "ORDER", shop + 1, BEGIN, null);
    Map<String, Object> result = report(shop, FIRST, FIRST);
    assertEquals(1, number(result, "tracked_orders"));
    assertEquals(0, number(result, "paid_orders"));
    assertEquals(0.0, rate(result, "payment_rate"), 0.000001);
    assertNull(result.get("use_rate"));
    assertNull(result.get("visit_order_rate"));
    assertNull(result.get("claim_order_rate"));
  }

  private BehaviorEvent event(
      long store, Long user, String source, String action, long object, long time, String visitor) {
    BehaviorEvent event =
        BehaviorEvent.current(
            UUID.randomUUID().toString(), store, user, action, time, source, object, visitor);
    aggregation.accept(event);
    return event;
  }

  private Map<String, Object> report(long store, LocalDate from, LocalDate to) {
    Result<Map<String, Object>> result = activity.report(store, from, to);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return result.getData();
  }

  private long number(Map<String, Object> row, String key) {
    return ((Number) row.get(key)).longValue();
  }

  private double rate(Map<String, Object> row, String key) {
    return ((Number) row.get(key)).doubleValue();
  }
}
