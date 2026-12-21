package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.service.ISeckillService;
import com.citylens.service.IStockReleaseService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 独立核对数据库中的实物库存与 Redis 中可继续抢购的库存。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
class StockReleaseIntegrationTest {
  @Autowired private ISeckillService coordinator;
  @Autowired private IStockReleaseService releases;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  private Long voucher;
  private long firstOrder;

  @BeforeEach
  void checkDatabase() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    firstOrder =
        ThreadLocalRandom.current()
            .nextLong(7_000_000_000_000_000_000L, 8_000_000_000_000_000_000L);
  }

  private void createActivity(int total, int databaseStock) {
    // 每项测试使用独立的券号和 Redis 键。初始入口库存为零，表示所有名额均已受理。
    // 仅预占尚未落库的名额仍计入数据库库存，所以两处起始值可能不同。
    long candidate = ThreadLocalRandom.current().nextLong(1_000_000_000L, 2_000_000_000L);
    jdbc.update(
        "INSERT INTO tb_seckill_activity(voucher_id,total_stock,has_published) VALUES(?,?,1)",
        candidate,
        total);
    voucher = candidate;
    jdbc.update(
        "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time)"
            + " VALUES(?,?,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(HOUR,1,NOW()))",
        voucher,
        databaseStock);
    redis.opsForValue().set("seckill:stock:" + voucher, "0");
    redis.opsForHash().put("seckill:activity:" + voucher, "state", "ACTIVE");
  }

  private void reserve(int offset, Integer orderStatus) {
    long order = firstOrder + offset;
    long buyer = 38001L + offset;
    // 未落库时只有 PROCESSING 预约，不能凭缺少订单就判定失败。已落库订单即使后来关闭
    // 或退款，原始履约事实仍是 SUCCESS，购买人资格也必须继续保留。
    jdbc.update(
        "INSERT INTO tb_seckill_reservation(order_id,voucher_id,user_id,state) VALUES(?,?,?,?)",
        order,
        voucher,
        buyer,
        orderStatus == null ? "PROCESSING" : "SUCCESS");
    if (orderStatus != null) {
      jdbc.update(
          "INSERT INTO tb_voucher_order"
              + "(id,user_id,voucher_id,status,pay_value_snapshot,voucher_type_snapshot)"
              + " VALUES(?,?,?,?,1200,1)",
          order,
          buyer,
          voucher,
          orderStatus);
    }
    redis
        .opsForHash()
        .put("seckill:requests:" + voucher, String.valueOf(buyer), String.valueOf(order));
    redis.opsForSet().add("seckill:order:" + voucher, String.valueOf(buyer));
  }

  @AfterEach
  void removeIsolatedActivity() {
    if (voucher != null) {
      jdbc.update("DELETE FROM tb_stock_release WHERE voucher_id=?", voucher);
      jdbc.update("DELETE FROM tb_seckill_reservation WHERE voucher_id=?", voucher);
      jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", voucher);
      jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=?", voucher);
      jdbc.update("DELETE FROM tb_seckill_activity WHERE voucher_id=?", voucher);
      redis.delete(
          List.of(
              "seckill:stock:" + voucher,
              "seckill:activity:" + voucher,
              "seckill:requests:" + voucher,
              "seckill:order:" + voucher,
              "seckill:released:" + voucher));
    }
  }

  @Test
  void closedAndRefundedOrdersReturnOneSlotEachWithoutReopeningBuyerEligibility() {
    createActivity(3, 0);
    reserve(0, 4);
    reserve(1, 6);
    reserve(2, 2);
    // 三笔成功履约，关闭与退款各返还一张，已付款用户继续持券。重跑时不再新增补偿。
    assertEquals(2, releases.reconcile(voucher));
    assertEquals(0, releases.reconcile(voucher));
    assertStock(2, 2);
    assertEquals(2, count("SELECT COUNT(*) FROM tb_stock_release WHERE voucher_id=?"));
    assertEquals(
        2,
        count(
            "SELECT COUNT(*) FROM tb_stock_release WHERE voucher_id=? AND state='DONE'"
                + " AND after_stock=before_stock+1 AND redis_after=redis_before+1"
                + " AND reason IS NOT NULL"));
    for (int offset = 0; offset < 2; offset++) {
      String buyer = String.valueOf(38001 + offset);
      String original = String.valueOf(firstOrder + offset);
      assertEquals(original, redis.opsForHash().get("seckill:requests:" + voucher, buyer));
      assertTrue(redis.opsForSet().isMember("seckill:order:" + voucher, buyer));
      assertNotNull(redis.opsForHash().get("seckill:released:" + voucher, original));
    }
  }

  @Test
  void processingAndPaidReservationsAreNotReleasable() {
    createActivity(2, 1);
    reserve(0, null);
    reserve(1, 2);
    // 可售库存 = 总库存 2 - 已付款 1 - 在途 1。不能直接把数据库的 1 覆盖到 Redis。
    assertEquals(0, releases.reconcile(voucher));
    assertStock(1, 0);
    assertEquals(0, count("SELECT COUNT(*) FROM tb_stock_release WHERE voucher_id=?"));
  }

  @Test
  void missingRedisStockLeavesRetryableWorkWithoutIncrementingMysqlTwice() {
    createActivity(1, 0);
    reserve(0, 4);
    String key = "seckill:stock:" + voucher;
    redis.delete(key);
    // 数据库已提交，Redis 库存基线却丢失。不能用 INCR 从零猜测，也不能跳过待处理流水。
    assertEquals(0, releases.reconcile(voucher));
    assertFalse(redis.hasKey(key));
    assertEquals(1, databaseStock());
    assertEquals(
        1, count("SELECT COUNT(*) FROM tb_stock_release WHERE voucher_id=? AND state='PENDING'"));
    // 释放记录在 MySQL 内已经生效，Redis 故障只影响执行库存，不能把它当成数据库超卖。
    Map<?, ?> snapshot =
        (Map<?, ?>) coordinator.queryInventoryReconciliationReport(voucher).getData();
    assertEquals(1L, snapshot.get("released_orders"));
    assertEquals(1L, snapshot.get("persisted_orders"));
    assertEquals(true, snapshot.get("database_consistent"));
    assertNull(snapshot.get("redis_difference"));
    redis.opsForValue().set(key, "0");
    assertEquals(1, releases.reconcile(voucher));
    assertEquals(0, releases.reconcile(voucher));
    assertStock(1, 1);
    assertEquals(
        1, count("SELECT COUNT(*) FROM tb_stock_release WHERE voucher_id=? AND state='DONE'"));
  }

  @Test
  void retryAfterRedisWriteOnlyConfirmsTheExistingRelease() {
    createActivity(1, 0);
    reserve(0, 6);
    assertEquals(1, releases.reconcile(voucher));
    // 还原 Redis 已执行成功、MySQL 最终确认前进程退出的时序。第一次执行的 Redis 标记保留，
    // 重试应恢复补偿前后值并确认流水，不能再次向任何一侧补库存。
    jdbc.update(
        "UPDATE tb_stock_release SET state='PENDING',redis_before=NULL,redis_after=NULL"
            + " WHERE order_id=?",
        firstOrder);
    assertEquals(1, releases.reconcile(voucher));
    assertStock(1, 1);
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM tb_stock_release WHERE voucher_id=? AND state='DONE'"
                + " AND redis_before=0 AND redis_after=1 AND before_stock=0 AND after_stock=1"));
  }

  private void assertStock(int expectedDatabase, int expectedRedis) {
    assertEquals(expectedDatabase, databaseStock());
    assertEquals(
        String.valueOf(expectedRedis), redis.opsForValue().get("seckill:stock:" + voucher));
  }

  private int databaseStock() {
    return jdbc.queryForObject(
        "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, voucher);
  }

  private int count(String sql) {
    return jdbc.queryForObject(sql, Integer.class, voucher);
  }
}
