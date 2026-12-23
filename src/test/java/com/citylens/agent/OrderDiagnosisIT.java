package com.citylens.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.agent.diagnosis.Diagnosis;
import com.citylens.agent.diagnosis.OrderDiagnosis;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.dto.UserDTO;
import com.citylens.reliability.RateLimiter;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 真实专库、原订单服务及 Redis 投影。临时 SQL 在事务中回滚，不写入业务队列。 */
@SpringBootTest(
    properties = {
      "citylens.agent.v2.enabled=true",
      "citylens.reliability.scheduling-enabled=false",
      "citylens.analytics.enabled=false",
      "citylens.mq.enabled=false"
    })
@Transactional
class OrderDiagnosisIT {
  @Autowired private OrderDiagnosis diagnosis;
  @Autowired private AgentReadTools tools;
  @Autowired private RateLimiter original;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private MeterRegistry meters;

  private final long buyer = ThreadLocalRandom.current().nextLong(850000000L, 900000000L);
  private final String user = Long.toString(buyer);
  private final String shared = "limit:order-read:" + user;
  private final String reads = "limit:agent:order-read:" + user;
  private final String turns = "limit:agent:order:" + user;
  private final long voucher = buyer + 20L;
  private final long id = 10000000000000000L + buyer;
  private final String request = "seckill:request:" + id;
  private final String mapping = "seckill:requests:" + voucher;

  @BeforeEach
  void setup() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
    var principal = new UserDTO();
    principal.setId(buyer);
    UserHolder.saveUser(principal);
  }

  @AfterEach
  void logout() {
    UserHolder.removeUser();
    redis.delete(
        List.of(
            request,
            mapping,
            "limit:agent:tool:" + user,
            turns,
            reads,
            shared));
  }

  private long expires(String key) {
    var query = RedisScript.of("return redis.call('PEXPIRETIME', KEYS[1])", Long.class);
    return redis.execute(query, List.of(key));
  }

  @Test
  void assistantUsesTheExistingSiteDeadlineEvenWhenTheOldKeysStartedApart() {
    var operations = meters.counter("citylens.agent.limited", "reason", "agent_operations");
    var readsLimit = meters.counter("citylens.agent.limited", "reason", "agent_reads");
    double beforeOperations = operations.count();
    double beforeReads = readsLimit.count();
    var values = redis.opsForValue();
    values.set(shared, "12", Duration.ofSeconds(8));
    values.set(reads, "11", Duration.ofSeconds(4));
    values.set(turns, "2", Duration.ofSeconds(5));
    long deadline = expires(shared);
    long turnDeadline = expires(turns);
    tools.reserveOrderRead(user);
    assertEquals(deadline, expires(reads));
    assertEquals(deadline, expires(shared));
    assertEquals(turnDeadline, expires(turns));
    assertEquals("3", values.get(turns));
    assertEquals(429, assertThrows(TurnFailure.class, () -> tools.reserveOrderRead(user)).status());
    for (int i = 0; i < 6; i++) {
      tools.reserveSharedRead(user);
    }
    var exhausted = assertThrows(TurnFailure.class, () -> tools.reserveSharedRead(user));
    assertEquals(429, exhausted.status());
    assertEquals(beforeOperations + 1, operations.count());
    assertEquals(beforeReads + 1, readsLimit.count());
    assertEquals("18", values.get(reads));
    assertEquals("19", values.get(shared));
    for (int i = 0; i < 11; i++) {
      assertTrue(original.allow("order-read:" + user, 30, 1000));
    }
    assertFalse(original.allow("order-read:" + user, 30, 1000));
  }

  @Test
  void rejectedLegacyCounterCannotReopenEarlyInTheSameSiteWindow() {
    var values = redis.opsForValue();
    values.set(shared, "19", Duration.ofSeconds(8));
    values.set(reads, "18", Duration.ofSeconds(3));
    long deadline = expires(shared);
    var failure = assertThrows(TurnFailure.class, () -> tools.reserveVoucherRead(user));
    assertEquals(429, failure.status());
    assertEquals("19", values.get(shared));
    assertEquals("18", values.get(reads));
    assertEquals(deadline, expires(shared));
    assertEquals(deadline, expires(reads));
    assertFalse(redis.hasKey(turns));
  }

  @Test
  void refusingBothVoucherReadsLeavesTheLastSiteReadAvailable() {
    var sharedLimit = meters.counter("citylens.agent.limited", "reason", "shared_order");
    double before = sharedLimit.count();
    var values = redis.opsForValue();
    values.set(shared, "29", Duration.ofSeconds(5));
    long deadline = expires(shared);
    for (int i = 0; i < 2; i++) {
      var error = assertThrows(TurnFailure.class, () -> tools.reserveVoucherRead(user));
      assertEquals(429, error.status());
    }
    assertEquals(before + 2, sharedLimit.count());
    assertEquals("29", values.get(shared));
    assertEquals(deadline, expires(shared));
    assertFalse(redis.hasKey(turns));
    assertFalse(redis.hasKey(reads));
    assertTrue(original.allow("order-read:" + user, 30, 1000));
  }

  @Test
  void concurrentVoucherRequestsCompeteForOnePairWithoutPartialDebits() throws Exception {
    var values = redis.opsForValue();
    values.set(shared, "28", Duration.ofSeconds(10));
    long deadline = expires(shared);
    var start = new CountDownLatch(1);
    var results = new ArrayList<Future<Boolean>>();
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 12; i++) {
        results.add(
            workers.submit(
                () -> {
                  start.await();
                  try {
                    tools.reserveVoucherRead(user);
                    return true;
                  } catch (TurnFailure failure) {
                    assertEquals(429, failure.status());
                    return false;
                  }
                }));
      }
      start.countDown();
      int accepted = 0;
      for (var result : results) {
        if (result.get(5, TimeUnit.SECONDS)) {
          accepted++;
        }
      }
      assertEquals(1, accepted);
    }
    assertEquals("30", values.get(shared));
    assertEquals("2", values.get(reads));
    assertEquals("1", values.get(turns));
    assertEquals(deadline, expires(shared));
    assertEquals(deadline, expires(reads));
  }

  @Test
  void newWindowDoesNotInheritAReadCounterFromAnExpiredSiteWindow() {
    redis.opsForValue().set(reads, "18", Duration.ofSeconds(4));
    tools.reserveOrderRead(user);
    assertEquals("1", redis.opsForValue().get(reads));
    assertEquals("1", redis.opsForValue().get(shared));
    assertEquals(expires(shared), expires(reads));
    long ttl = redis.getExpire(shared, TimeUnit.MILLISECONDS);
    assertTrue(ttl > 0 && ttl <= 1000);
  }

  @Test
  void openingASiteWindowDoesNotResetTheExistingOperationDeadline() {
    redis.opsForValue().set(turns, "2", Duration.ofSeconds(5));
    long deadline = expires(turns);
    tools.reserveOrderRead(user);
    assertEquals(deadline, expires(turns));
    assertEquals("3", redis.opsForValue().get(turns));
    assertEquals(429, assertThrows(TurnFailure.class, () -> tools.reserveOrderRead(user)).status());
    assertEquals("1", redis.opsForValue().get(shared));
    assertEquals("1", redis.opsForValue().get(reads));
  }

  private void reserve(String state) {
    jdbc.update(
        "INSERT INTO tb_seckill_reservation(order_id,voucher_id,user_id,state,state_version,reason)"
            + " VALUES(?,?,?,?,2,'do-not-disclose')",
        id,
        voucher,
        buyer,
        state);
  }

  private void projection() {
    redis
        .opsForHash()
        .putAll(
            request,
            Map.of("userId", user, "voucherId", Long.toString(voucher), "state", "PROCESSING"));
    redis.opsForHash().put(mapping, user, Long.toString(id));
  }

  private void order(long number, long owner, int type, int state, Long cents) {
    jdbc.update(
        "INSERT INTO tb_voucher_order(id,user_id,voucher_id,voucher_type_snapshot,status,"
            + "pay_value_snapshot,create_time) VALUES(?,?,?,?,?,?,'2025-01-01 12:00:00')",
        number,
        owner,
        voucher,
        type,
        state,
        cents);
  }

  private void message(long target, String kind) {
    jdbc.update(
        "INSERT INTO tb_inbox(kind,event_key,recipient_id,actor_id,target_id,source_id)"
            + " VALUES(?,?,?,0,?,?)",
        kind,
        "p5:" + target,
        buyer,
        target,
        target);
  }

  private Diagnosis check(String kind, long number) {
    return diagnosis.diagnose(user, kind, Long.toString(number));
  }

  @Test
  void reservationOnlyInRedisNeedsTheVoucherOrRequestNumber() {
    projection();
    assertEquals("clarify", diagnosis.diagnose(user, "recent", "").status());
    var claim = check("voucher", voucher).records().getFirst();
    assertEquals("PROCESSING", claim.admission());
    assertEquals("NONE", claim.order());
    assertEquals(Long.toString(id), claim.progressId());
    assertEquals(claim, check("request", id).records().getFirst());
    assertEquals("PROCESSING", redis.opsForHash().get(request, "state"));
  }

  @Test
  void activeUniqueKeyFindsAnOwnedPendingRequestEvenWithoutAMapping() {
    reserve("REVIEW");
    var result = check("voucher", voucher);
    assertEquals("REVIEW", result.records().getFirst().admission());
    assertFalse(result.toString().contains("do-not-disclose"));
    assertFalse(redis.hasKey(mapping));
    assertEquals(
        "REVIEW",
        jdbc.queryForObject(
            "SELECT state FROM tb_seckill_reservation WHERE order_id=?", String.class, id));
  }

  @Test
  void databaseSuccessWinsOverAnOldProjectionAndReviewDoesNotPostMoney() {
    reserve("SUCCESS");
    projection();
    order(id, buyer, 1, 1, 8900L);
    jdbc.update(
        "INSERT INTO tb_order_transition(order_id,from_status,to_status,reason,business_ref)"
            + " VALUES(?,NULL,1,'private-reason','private-ref')",
        id);
    jdbc.update(
        "INSERT INTO"
            + " tb_channel_payment(order_id,channel,payment_no,amount_cents,channel_trade_no,state)"
            + " VALUES(?,'ALIPAY',?,8900,?,'REVIEW')",
        id,
        "A" + id,
        "private-trade-" + id);
    var answer = check("request", id);
    var row = answer.records().getFirst();
    assertEquals("SUCCESS", row.admission());
    assertEquals("UNPAID", row.order());
    assertEquals("支付宝沙箱", row.environment());
    assertTrue(row.payment().contains("请勿重复支付"));
    assertTrue(row.history().contains("待支付"));
    assertFalse(answer.toString().contains("private-"));
    assertEquals(
        "REVIEW",
        jdbc.queryForObject(
            "SELECT state FROM tb_channel_payment WHERE order_id=?", String.class, id));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?", Integer.class, id));
    assertEquals("PROCESSING", redis.opsForHash().get(request, "state"));
  }

  @Test
  void missingAndForeignIdentifiersShareTheSameDenial() {
    order(id, buyer + 1, 0, 2, 0L);
    var foreign = assertThrows(TurnFailure.class, () -> check("order", id));
    var missing = assertThrows(TurnFailure.class, () -> check("order", id + 1));
    assertEquals(404, foreign.status());
    assertEquals(foreign.status(), missing.status());
    assertEquals(foreign.getMessage(), missing.getMessage());
  }

  @Test
  void freeVoucherAndMissingSnapshotAreDifferentWhenCurrentPriceIsZero() {
    jdbc.update(
        "INSERT INTO tb_voucher(id,shop_id,title,pay_value,actual_value,type,status)"
            + " VALUES(?,1,'演练',0,10000,0,1)",
        voucher);
    order(id, buyer, 0, 2, null);
    order(id + 1, buyer, 0, 2, 0L);
    var unknown = check("order", id).records().getFirst();
    assertNull(unknown.amountCents());
    assertTrue(unknown.history().contains("未查到状态流水"));
    assertFalse(unknown.payment().contains("免费"));
    assertTrue(check("order", id + 1).records().getFirst().payment().contains("免费券已领取"));
  }

  @Test
  void reissueCandidatesKeepHistoricalAmountsWhenTimesAreEqual() {
    order(id, buyer, 0, 4, 8900L);
    order(id + 1, buyer, 0, 1, 9900L);
    var options = check("voucher", voucher).candidates();
    assertEquals(2, options.size());
    assertEquals(Long.toString(id + 1), options.getFirst().id());
    assertTrue(options.getFirst().label().contains("99.00"));
    assertTrue(options.getLast().label().contains("89.00"));
  }

  @Test
  void onlyVisibleNoticesContributeCandidatesAndNoReadFlagChanges() {
    reserve("FAILED");
    message(id, "FAILED");
    message(id + 1, "FAILED");
    message(id + 2, "LIKE");
    order(id + 3, buyer + 1, 1, 1, 8900L);
    message(id + 3, "SECKILL");
    var result = diagnosis.diagnose(user, "recent", "");
    assertEquals("FAILED", result.records().getFirst().admission());
    assertFalse(result.toString().contains("do-not-disclose"));
    assertEquals(
        4,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_inbox WHERE recipient_id=? AND read_at IS NULL",
            Integer.class,
            buyer));
  }
}
