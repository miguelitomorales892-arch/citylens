package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.analytics.BehaviorEvent;
import com.citylens.analytics.KafkaBehaviorTransport;
import com.citylens.dto.Result;
import com.citylens.entity.Shop;
import com.citylens.mapper.MerchantMapper;
import com.citylens.mapper.VoucherRedemptionMapper;
import com.citylens.service.IActivityService;
import com.citylens.service.IBehaviorAggregationService;
import com.citylens.service.IMerchantService;
import com.citylens.service.IShopService;
import com.citylens.service.impl.MerchantServiceImpl;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** 商户、订单、渠道流水、事件和授权都写入隔离测试库，由测试事务统一回滚。 */
@SpringBootTest(
    properties = {
      "citylens.reliability.scheduling-enabled=false",
      "citylens.analytics.enabled=true"
    })
@Transactional
class MerchantIntegrationTest {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final LocalDate FIRST = LocalDate.of(2025, 3, 1);
  private static final LocalDate SECOND = FIRST.plusDays(1);
  private static final long BEGIN = FIRST.atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
  private static final long MIDNIGHT = SECOND.atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
  private static final long END =
      SECOND.plusDays(1).atStartOfDay(SHANGHAI).toInstant().toEpochMilli();

  // Kafka 真实传输已在第 14、15 项验证。本例只替换传输线程，手工控制分析事件何时到达实际聚合服务。
  @MockitoBean private KafkaBehaviorTransport transport;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private IShopService shops;
  @Autowired private IBehaviorAggregationService aggregation;
  @Autowired private IMerchantService merchants;
  @Autowired private IActivityService activity;
  @Autowired private MerchantMapper merchantMapper;
  @Autowired private VoucherRedemptionMapper operators;
  @Autowired private ObjectMapper json;

  private final long operator = ThreadLocalRandom.current().nextLong(810000000000L, 890000000000L);
  private final long other = operator + 1;
  private final long buyer = operator + 2;
  private long a;
  private long b;

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    a = shop("甲店", operator);
    b = shop("乙店", other);
  }

  private long shop(String name, long clerk) {
    Shop shop =
        new Shop()
            .setTypeId(1L)
            .setName(name)
            .setAddress("看板测试地址")
            .setImages("")
            .setX(121.0)
            .setY(31.0)
            .setSold(0)
            .setComments(0)
            .setScore(45);
    assertTrue(shops.save(shop));
    jdbc.update("INSERT INTO tb_shop_operator(shop_id,user_id) VALUES(?,?)", shop.getId(), clerk);
    return shop.getId();
  }

  @Test
  void authorizedShopListAndDashboardRejectCrossShopRequests() {
    Result<List<Map<String, Object>>> result = merchants.shops(operator);
    assertTrue(result.getSuccess());
    assertEquals(1, result.getData().size());
    assertEquals(a, number(result.getData().getFirst(), "id"));
    assertEquals("甲店", result.getData().getFirst().get("name"));
    assertFalse(merchants.dashboard(operator, b, FIRST, SECOND).getSuccess());
    assertFalse(merchants.dashboard(other, a, FIRST, SECOND).getSuccess());
    assertEquals("EMPTY", dashboard(operator, a, FIRST, SECOND).get("status"));
  }

  @Test
  void dailyTrendAndTotalsSeparateMockSandboxFreeAndRefundedOrders() {
    long mock = operator + 10;
    long free = operator + 11;
    long sandbox = operator + 12;
    order(mock, a, 3, 1200, "MOCK");
    order(free, a, 2, 0, null);
    order(sandbox, a, 6, 1200, "ALIPAY");
    // 第一天三张券，一张模拟支付、一张免费领取、一张次日才支付。免费领取不产生支付事件。
    record(a, "SHOP", "VISIT", a, BEGIN);
    record(a, "SHOP", "VISIT", a, BEGIN + 1);
    record(a, "BLOG", "LIKE", 501, BEGIN + 2);
    record(a, "ORDINARY", "ORDER", mock, BEGIN + 3);
    record(a, "ORDINARY", "PAID", mock, BEGIN + 4);
    record(a, "ORDINARY", "ORDER", free, BEGIN + 5);
    record(a, "ORDINARY", "ORDER", sandbox, MIDNIGHT - 1);
    // 次日零点及当日最后一毫秒都在统计范围内，次日之后的访问不能进入这张报表。
    record(a, "ORDINARY", "PAID", sandbox, MIDNIGHT);
    record(a, "ORDER", "USE", mock, MIDNIGHT + 1);
    record(a, "SHOP", "VISIT", a, MIDNIGHT + 2);
    record(a, "ORDER", "REFUND", sandbox, END - 1);
    record(a, "SHOP", "VISIT", a, END);
    record(b, "SHOP", "VISIT", b, BEGIN);

    Map<String, Object> full = dashboard(operator, a, FIRST, SECOND);
    assertEquals("READY", full.get("status"));
    assertEquals(END - 1, number(full, "latest_event_ms"));
    assertTrue(number(full, "as_of_ms") >= END - 1);
    assertEquals(0, number(full, "pending"));
    Map<?, ?> summary = (Map<?, ?>) full.get("summary");
    assertEquals(3, number(summary, "pv"));
    assertEquals(1, number(summary, "likes"));
    assertEquals(3, number(summary, "orders"));
    assertEquals(2, number(summary, "payments"));
    assertEquals(1, number(summary, "uses"));
    assertEquals(1, number(summary, "refunds"));
    assertChannels(summary, 1, 1, 1);

    List<?> trend = (List<?>) full.get("trend");
    assertEquals(2, trend.size());
    Map<?, ?> dayOne = (Map<?, ?>) trend.getFirst();
    Map<?, ?> dayTwo = (Map<?, ?>) trend.getLast();
    assertEquals(FIRST.toString(), dayOne.get("date").toString());
    assertEquals(SECOND.toString(), dayTwo.get("date").toString());
    assertEquals(2, number(dayOne, "pv"));
    assertEquals(3, number(dayOne, "orders"));
    assertEquals(1, number(dayOne, "payments"));
    assertChannels(dayOne, 1, 0, 1);
    assertEquals(1, number(dayTwo, "pv"));
    assertEquals(0, number(dayTwo, "orders"));
    assertEquals(1, number(dayTwo, "payments"));
    assertEquals(1, number(dayTwo, "refunds"));
    assertEquals(1, number(dayTwo, "uses"));
    assertChannels(dayTwo, 0, 1, 0);

    // 单独切到第二天，沙箱付款和退款仍按发生日统计。另一家店铺只应看见自己的一次访问。
    Map<?, ?> second = (Map<?, ?>) dashboard(operator, a, SECOND, SECOND).get("summary");
    assertChannels(second, 0, 1, 0);
    Map<?, ?> separate = (Map<?, ?>) dashboard(other, b, FIRST, SECOND).get("summary");
    assertEquals(1, number(separate, "pv"));
    assertEquals(0, number(separate, "orders"));
    assertChannels(separate, 0, 0, 0);
  }

  private void assertChannels(Map<?, ?> data, long mock, long sandbox, long free) {
    assertEquals(mock, number(data, "mock_payments"));
    assertEquals(sandbox, number(data, "sandbox_payments"));
    assertEquals(free, number(data, "free_claims"));
  }

  private void order(long id, long shop, int status, long amount, String channel) {
    jdbc.update(
        "INSERT INTO tb_voucher_order(id,user_id,voucher_id,shop_id_snapshot,status,"
            + "pay_value_snapshot,voucher_type_snapshot) VALUES(?,?,?,?,?,?,0)",
        id,
        buyer,
        id,
        shop,
        status,
        amount);
    if (channel != null) {
      jdbc.update(
          "INSERT INTO tb_channel_payment(order_id,channel,payment_no,amount_cents,state)"
              + " VALUES(?,?,?,?,'PAID')",
          id,
          channel,
          channel + id,
          amount);
    }
  }

  @Test
  void delayedEventBecomesVisibleOnlyAfterAggregation() {
    // 第一天的消息已发往 Kafka，第二天和乙店也各有一条待消费消息。按业务时间及店铺隔离待处理量。
    BehaviorEvent late = pendingVisit(a, BEGIN);
    pendingVisit(a, MIDNIGHT);
    pendingVisit(b, BEGIN);
    Map<String, Object> waiting = dashboard(operator, a, FIRST, FIRST);
    assertEquals("PENDING", waiting.get("status"));
    assertEquals(1, number(waiting, "pending"));
    assertEquals(0, number((Map<?, ?>) waiting.get("summary"), "pv"));
    aggregation.accept(late);
    aggregation.accept(late);
    Map<String, Object> ready = dashboard(operator, a, FIRST, FIRST);
    assertEquals("READY", ready.get("status"));
    assertEquals(0, number(ready, "pending"));
    assertEquals(BEGIN, number(ready, "latest_event_ms"));
    assertEquals(1, number((Map<?, ?>) ready.get("summary"), "pv"));
    assertEquals("PENDING", dashboard(other, b, FIRST, FIRST).get("status"));
    assertEquals("PENDING", dashboard(operator, a, SECOND, SECOND).get("status"));
  }

  @Test
  void disabledAnalyticsDoesNotPresentZerosAsBusinessResults() {
    // 独立构造未启用分析的实例，布尔配置默认关闭。复用真实授权查询，不修改 Spring 容器的共享开关。
    IMerchantService disabled = new MerchantServiceImpl(merchantMapper, operators, activity);
    var result = disabled.dashboard(operator, a, FIRST, SECOND);
    assertTrue(result.getSuccess());
    assertEquals("DISABLED", result.getData().get("status"));
    assertFalse(result.getData().containsKey("summary"));
    assertFalse(disabled.dashboard(operator, b, FIRST, SECOND).getSuccess());
  }

  private BehaviorEvent pendingVisit(long shop, long time) {
    BehaviorEvent event =
        BehaviorEvent.current(
            UUID.randomUUID().toString(), shop, buyer, "VISIT", time, "SHOP", shop, null);
    jdbc.update(
        "INSERT INTO tb_behavior_outbox(event_id,shop_id,payload,state) VALUES(?,?,?,'SENT')",
        event.getEventId(),
        shop,
        json.writeValueAsString(event));
    return event;
  }

  private void record(long shop, String source, String action, long object, long time) {
    aggregation.accept(
        BehaviorEvent.current(
            UUID.randomUUID().toString(), shop, buyer, action, time, source, object, null));
  }

  private Map<String, Object> dashboard(long user, long shop, LocalDate from, LocalDate to) {
    Result<Map<String, Object>> result = merchants.dashboard(user, shop, from, to);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return result.getData();
  }

  private long number(Map<?, ?> row, String field) {
    return ((Number) row.get(field)).longValue();
  }
}
