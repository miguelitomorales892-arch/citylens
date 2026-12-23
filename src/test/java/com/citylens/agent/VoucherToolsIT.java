package com.citylens.agent;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.session.TurnStore;
import com.citylens.agent.tools.VoucherTools;
import com.citylens.agent.tools.VoucherTools.Batch;
import com.citylens.agent.tools.VoucherTools.Offer;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Voucher;
import com.citylens.mapper.VoucherMapper;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IVoucherOrderService;
import com.citylens.service.IVoucherService;
import com.citylens.service.impl.VoucherServiceImpl;
import com.citylens.utils.RedisConstants;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 真实专库和原服务差分。所有 SQL 回滚，Redis 只清理本例生成的键。 */
@SpringBootTest(
    properties = {
      "citylens.agent.v2.enabled=true",
      "citylens.reliability.scheduling-enabled=false",
      "citylens.analytics.enabled=false",
      "citylens.mq.enabled=false"
    })
@Transactional
class VoucherToolsIT {
  private static final String RULE = "V1：全时段全单抵扣，单张使用，不叠加，可补差，无附加费";
  private static final long SHOP = 840001L;
  private static final long OTHER = 840002L;
  @Autowired private VoucherTools tools;
  @Autowired private IVoucherService original;
  @Autowired private IVoucherOrderService orders;
  @Autowired private VoucherMapper mapper;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private RateLimiter limits;
  private final long buyer = ThreadLocalRandom.current().nextLong(800000000, 900000000);
  private final List<String> temporary = new ArrayList<>();

  @BeforeEach
  void isolate() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
    login(buyer);
  }

  private void login(long id) {
    UserDTO user = new UserDTO();
    user.setId(id);
    UserHolder.saveUser(user);
  }

  @AfterEach
  void cleanup() {
    UserHolder.removeUser();
    if (!temporary.isEmpty()) {
      redis.delete(temporary);
    }
  }

  private void issue(long id, long shop, String name, long pay, long face, int type, int status) {
    jdbc.update(
        "INSERT INTO tb_voucher (id,shop_id,title,pay_value,actual_value,type,status,rules)"
            + " VALUES (?,?,?,?,?,?,?,?)",
        id,
        shop,
        name,
        pay,
        face,
        type,
        status,
        RULE);
  }

  private void sale(long id, int stock) {
    issue(id, OTHER, "限时券", 8800, 10000, 1, 1);
    jdbc.update(
        "INSERT INTO tb_seckill_voucher (voucher_id,stock,begin_time,end_time)"
            + " VALUES (?,?,NOW()-INTERVAL 1 HOUR,NOW()+INTERVAL 1 HOUR)",
        id,
        stock);
    String activity = "seckill:activity:" + id;
    String count = "seckill:stock:" + id;
    assertFalse(redis.hasKey(activity));
    assertFalse(redis.hasKey(count));
    temporary.add(activity);
    temporary.add(count);
    long now = System.currentTimeMillis();
    redis
        .opsForHash()
        .putAll(
            activity,
            Map.of(
                "state",
                "ACTIVE",
                "begin",
                String.valueOf(now - 3600000),
                "end",
                String.valueOf(now + 3600000)));
    redis.expire(activity, Duration.ofMinutes(3));
    redis.opsForValue().set(count, String.valueOf(stock), Duration.ofMinutes(3));
  }

  private List<Long> snapshot() {
    return List.of(
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Long.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_channel_payment", Long.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_business_outbox", Long.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_behavior_event", Long.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_order_transition", Long.class),
        jdbc.queryForObject("SELECT COALESCE(SUM(stock),0) FROM tb_seckill_voucher", Long.class));
  }

  @Test
  void ordinaryBatchMatchesOriginalFieldsExactlyAndIgnoresDelisted() {
    issue(841001, SHOP, "A券", 8900, 10000, 0, 1);
    issue(841002, SHOP, "B券", 16900, 20000, 0, 1);
    issue(841003, OTHER, "免费券", 0, 1000, 0, 1);
    issue(841004, OTHER, "下架券", 5900, 10000, 0, 2);
    List<Long> shops = List.of(OTHER, SHOP);
    List<Long> before = snapshot();
    List<Voucher> expected = original.queryVoucherBatch(shops).getData();
    Batch batch = tools.batch(String.valueOf(buyer), shops, 25000L, false);
    List<Offer> rows = batch.byShop().values().stream().flatMap(List::stream).toList();
    assertFalse(batch.incomplete());
    assertEquals(3, rows.size());
    assertEquals(expected.size(), rows.size());
    for (int i = 0; i < expected.size(); i++) {
      Voucher prior = expected.get(i);
      Offer row = rows.get(i);
      assertEquals(prior.getId().toString(), row.id());
      assertEquals(prior.getShopId().toString(), row.shopId());
      assertEquals(prior.getTitle(), row.title());
      assertEquals(prior.getRules(), row.rules());
      assertEquals(prior.getPayValue(), row.payCents());
      assertEquals(prior.getActualValue(), row.faceCents());
      assertEquals(prior.getOrderable(), row.admission().equals("open"));
    }
    assertEquals(List.of(24000L, 23900L, 21900L), rows.stream().map(Offer::spendCents).toList());
    assertEquals(before, snapshot());
  }

  @Test
  void heldOrderUsesSnapshotOnlyWithinCurrentUserAndShop() {
    issue(841001, SHOP, "A券", 8900, 10000, 0, 1);
    issue(841002, SHOP, "B券", 16900, 20000, 0, 1);
    jdbc.update(
        "INSERT INTO tb_voucher_order (id,user_id,voucher_id,status,shop_id_snapshot,"
            + " pay_value_snapshot,rules_snapshot,title_snapshot,voucher_type_snapshot)"
            + " VALUES (?,?,841002,2,?,16900,?,'B券',0)",
        buyer,
        buyer,
        SHOP,
        RULE);
    List<Long> before = snapshot();
    List<Offer> mine =
        tools.batch(String.valueOf(buyer), List.of(SHOP), 25000L, true).byShop().get(SHOP);
    assertEquals("unconfirmed", mine.getFirst().ownership());
    assertEquals("held", mine.getLast().ownership());
    assertEquals(16900L, mine.getLast().historicalCents());
    assertEquals(5000L, mine.getLast().spendCents());
    login(buyer + 1);
    Offer other =
        tools
            .batch(String.valueOf(buyer + 1), List.of(SHOP), 25000L, true)
            .byShop()
            .get(SHOP)
            .getLast();
    assertEquals("unconfirmed", other.ownership());
    assertNull(other.historicalCents());
    assertEquals(21900L, other.spendCents());
    assertEquals(before, snapshot());
  }

  @Test
  void cancelledThenHeldWithinOneSecondKeepsTheNewerEntitlement() {
    issue(841002, SHOP, "B券", 16900, 20000, 0, 1);
    jdbc.update(
        "INSERT INTO tb_voucher_order (id,user_id,voucher_id,status,shop_id_snapshot,"
            + " pay_value_snapshot,rules_snapshot,title_snapshot,voucher_type_snapshot,create_time)"
            + " VALUES (?,?,841002,4,?,15900,?,'B券',0,NOW()),"
            + " (?,?,841002,2,?,16900,?,'B券',0,NOW())",
        buyer,
        buyer,
        SHOP,
        RULE,
        buyer + 1,
        buyer,
        SHOP,
        RULE);
    List<Long> before = snapshot();
    Offer current =
        tools
            .batch(String.valueOf(buyer), List.of(SHOP), 25000L, true)
            .byShop()
            .get(SHOP)
            .getFirst();
    assertEquals("held", current.ownership());
    assertEquals(16900L, current.historicalCents());
    assertEquals(5000L, current.spendCents());
    assertEquals(before, snapshot());
  }

  @Test
  void singleVoucherNeverUsesTheWalletDisplayFallbackAsHistoricalCost() {
    issue(841002, SHOP, "B券", 16900, 20000, 0, 1);
    jdbc.update(
        "INSERT INTO tb_voucher_order (id,user_id,voucher_id,status,shop_id_snapshot,"
            + " rules_snapshot,title_snapshot,voucher_type_snapshot)"
            + " VALUES (?,?,841002,2,?,?,'B券',0)",
        buyer,
        buyer,
        SHOP,
        RULE);
    var items = (List<?>) orders.queryMyOrders(1, true).getData();
    assertEquals(16900L, ((Map<?, ?>) items.getFirst()).get("pay_cents"));
    Offer checked =
        tools
            .batch(String.valueOf(buyer), List.of(SHOP), 25000L, true)
            .byShop()
            .get(SHOP)
            .getFirst();
    assertEquals("held", checked.ownership());
    assertNull(checked.historicalCents());
    assertEquals(5000L, checked.spendCents());
  }

  @Test
  void missingKeyCorruptTypeAndEmptyStockAreLocalToOneVoucherInARealRedisBatch() {
    assertEquals(ZoneOffset.UTC, ZoneId.systemDefault().normalized());
    long mysql = jdbc.queryForObject("SELECT UNIX_TIMESTAMP()", Long.class);
    Long server =
        redis.execute(
            new DefaultRedisScript<>("return tonumber(redis.call('TIME')[1])", Long.class),
            List.of());
    assertNotNull(server);
    long now = Instant.now().getEpochSecond();
    assertTrue(Math.abs(now - mysql) < 15 && Math.abs(now - server) < 15);
    sale(841011, 5);
    sale(841012, 5);
    sale(841013, 5);
    sale(841014, 0);
    redis.delete("seckill:activity:841012");
    redis.opsForValue().set("seckill:activity:841013", "invalid", Duration.ofMinutes(3));
    List<Long> before = snapshot();
    assertEquals(
        List.of(true, false, false, false),
        original.queryVoucherBatch(List.of(OTHER)).getData().stream()
            .map(Voucher::getOrderable)
            .toList());
    List<Offer> list =
        tools.batch(String.valueOf(buyer), List.of(OTHER), null, false).byShop().get(OTHER);
    assertEquals(
        List.of("open", "unknown", "unknown", "closed"),
        list.stream().map(Offer::admission).toList());
    assertEquals("5", redis.opsForValue().get("seckill:stock:841011"));
    assertEquals(before, snapshot());
  }

  @Test
  void onlyTheAdmissionReadFailsWhileLoginSessionAndRateLimitsStillWork() {
    sale(841015, 5);
    // 仅给本例的真实查券服务换一个代理，别的 Redis 命令照常执行。
    StringRedisTemplate gate = mock(StringRedisTemplate.class, delegatesTo(redis));
    List<String> keys = List.of("seckill:activity:841015", "seckill:stock:841015");
    doThrow(new RedisConnectionFailureException("模拟单独的准入读取异常"))
        .when(gate)
        .execute(any(RedisScript.class), eq(keys));
    VoucherServiceImpl service = new VoucherServiceImpl();
    ReflectionTestUtils.setField(service, "baseMapper", mapper);
    ReflectionTestUtils.setField(service, "stringRedisTemplate", gate);
    VoucherTools evaluator = new VoucherTools(service, orders);
    String token = UUID.randomUUID().toString();
    String tid = System.currentTimeMillis() + "-" + UUID.randomUUID();
    String loginKey = RedisConstants.LOGIN_USER_KEY + token;
    String rateKey = "agent:tool:" + buyer;
    temporary.addAll(
        List.of(loginKey, "agent:v2:turn:" + tid, "agent:v2:seen:" + tid, "limit:" + rateKey));
    gate.opsForHash().put(loginKey, "id", String.valueOf(buyer));
    gate.expire(loginKey, Duration.ofMinutes(3));
    TurnStore.Login login = new TurnStore.Login(token);
    TurnStore store = new TurnStore(gate, gate, gate, new SimpleMeterRegistry());
    TurnRequest input =
        TurnRequest.parse(
            ("{\"clientTurnId\":\"" + tid + "\",\"message\":\"现在能抢吗\"}").getBytes(UTF_8));
    var pending = store.begin(login, input);
    assertEquals("execute", pending.state());
    temporary.add("agent:v2:session:" + pending.sessionId());
    assertTrue(limits.allow(rateKey, 6, 1000));
    assertFalse(service.queryVoucherBatch(List.of(OTHER)).getData().getFirst().getOrderable());
    Offer offer =
        evaluator.batch(login.user(), List.of(OTHER), null, false).byShop().get(OTHER).getFirst();
    assertEquals("unknown", offer.admission());
    assertFalse(offer.admissionReason().contains("售罄"));
    verify(gate, times(2)).execute(any(RedisScript.class), eq(keys));
    assertEquals("completed", store.commit(login, input, pending.requestId(), "discover").state());
    assertEquals("completed", store.lookup(login, tid).state());
    assertEquals(login.user(), gate.opsForHash().get(loginKey, "id"));
    assertTrue(limits.allow(rateKey, 6, 1000));
    assertTrue(original.queryVoucherBatch(List.of(OTHER)).getData().getFirst().getOrderable());
    assertEquals("5", gate.opsForValue().get("seckill:stock:841015"));
  }
}
