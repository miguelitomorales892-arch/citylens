package com.citylens.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.alibaba.otter.canal.client.CanalConnector;
import com.citylens.FaultProbe;
import com.citylens.entity.Shop;
import com.citylens.service.impl.SeckillServiceImpl;
import com.citylens.utils.CacheClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"citylens.reliability.scheduling-enabled=false", "citylens.cdc.enabled=true"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CacheCdcIntegrationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired StringRedisTemplate redis;
  @Autowired CacheClient cache;
  @Autowired MemcacheStore shared;
  @Autowired MeterRegistry metrics;
  @Autowired SeckillServiceImpl seckill;
  @Autowired ApplicationContext context;

  @BeforeEach
  void guard() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    cache.invalidate("cache:shop:900201");
    cache.invalidate("cache:voucher-meta:900202");
    jdbc.update("DELETE FROM tb_voucher WHERE id=900202");
  }

  @Test
  void externalSqlWarmsCurrentValueAndMakesOldMemcacheNamespaceUnreachable() throws Exception {
    await(() -> metrics.get("citylens.cdc.connected").gauge().value() == 1);
    long id = 900201;
    String old = "cdc-old-" + System.nanoTime();
    String fresh = "cdc-new-" + System.nanoTime();

    jdbc.update(
        "INSERT INTO "
            + "tb_shop(id,name,type_id,images,area,address,x,y,"
            + "avg_price,sold,comments,score) VALUES(?, ?,1,'img','test','test',"
            + "1,1,1,1,1,50) ON DUPLICATE KEY UPDATE name=VALUES(name)",
        id,
        old);
    // read 会在未命中时自行回源。先等 Canal 预热两层缓存，避免插入和更新的失效操作交错。
    await(() -> warmed(id, old));
    assertEquals(old, read(id).getName());
    String before = version(id);
    jdbc.update(
        "UPDATE tb_shop SET name=? WHERE id=?",
        fresh,
        id); // Direct SQL bypasses service and Outbox.
    await(() -> !before.equals(version(id)) && warmed(id, fresh));
    assertEquals(fresh, read(id).getName());
    // Warming happens before the batch audit commits; wait for the independent durable
    // checkpoint.
    await(
        () ->
            jdbc.queryForObject(
                    "SELECT COUNT(*) FROM tb_cache_cdc_checkpoint WHERE "
                        + "destination='example' AND binlog_offset>0",
                    Long.class)
                > 0);
    CacheClient peer = new CacheClient(redis, shared);
    try {
      Shop value =
          peer.queryWithMutex(
              "cache:shop:",
              id,
              Shop.class,
              key -> {
                fail("A new instance must hit shared warm data");
                return null;
              },
              20L,
              TimeUnit.MINUTES);
      assertEquals(fresh, value.getName());
    } finally {
      peer.close();
    }
    jdbc.update("DELETE FROM tb_shop WHERE id=?", id);
    await(() -> read(id) == null);
    seckill.refreshMetrics();
    assertTrue(metrics.get("citylens.seckill.lag").gauge().value() >= 0);
  }

  @Test
  void voucherMoveInvalidatesBothShopAggregates() throws Exception {
    await(() -> metrics.get("citylens.cdc.connected").gauge().value() == 1);
    long id = 900202;
    jdbc.update(
        "INSERT INTO "
            + "tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(?,1,'cdc-voucher','rules',0,100,0,1) ON DUPLICATE KEY UPDATE "
            + "shop_id=1",
        id);
    await(() -> redis.opsForValue().get("cache:voucher-meta:" + id) != null);
    String oldOwner = revision("cache:voucher-list:1");
    String newOwner = revision("cache:voucher-list:2");

    jdbc.update("UPDATE tb_voucher SET shop_id=2,title='moved' WHERE id=?", id);
    await(
        () ->
            !oldOwner.equals(revision("cache:voucher-list:1"))
                && !newOwner.equals(revision("cache:voucher-list:2")));
    await(
        () -> {
          String raw = redis.opsForValue().get("cache:voucher-meta:" + id);
          return raw != null && raw.contains("moved");
        });
  }

  @Test
  void clientReconnectResumesAndProcessesSubsequentChange() throws Exception {
    await(() -> metrics.get("citylens.cdc.connected").gauge().value() == 1);
    CanalCacheConsumer consumer = context.getBean(CanalCacheConsumer.class);
    // 先确认本次新建的门店已由 Canal 主动预热，避免把首次加载误判为故障恢复。
    String old = "before-disconnect-" + System.nanoTime();
    String fresh = "during-disconnect-" + System.nanoTime();
    jdbc.update(
        "INSERT INTO tb_shop(name,type_id,images,address,x,y,sold,comments,score)"
            + " VALUES(?,1,'img','test',1,1,1,1,50)",
        old);
    long id = jdbc.queryForObject("SELECT id FROM tb_shop WHERE name=?", Long.class, old);
    try {
      await(() -> warmed(id, old) && checkpoint() != null);
      String before = version(id);
      String position = checkpoint();
      CanalConnector previous = (CanalConnector) ReflectionTestUtils.getField(consumer, "active");
      assertNotNull(previous);
      var errors = metrics.counter("citylens.cdc.connections", "result", "error");
      double initialErrors = errors.count();
      snapshot("before");
      var probe = FaultProbe.start("canal");
      previous.disconnect();
      // 只断开当前测试上下文的客户端，服务端和其他进程保持运行。用连接错误增量确认消费线程
      // 已发现断连，不能仅凭 disconnect() 返回就认为检测完成。
      await(() -> errors.count() > initialErrors);
      probe.detected();
      snapshot("disconnect");

      // 在重连退避期间直接改库，不调用店铺服务、不触发 Outbox。重连后必须从已有位点补读这次更新。
      assertEquals(1, jdbc.update("UPDATE tb_shop SET name=? WHERE id=?", fresh, id));
      await(
          () -> {
            Object active = ReflectionTestUtils.getField(consumer, "active");
            return active != null
                && active != previous
                && metrics.get("citylens.cdc.connected").gauge().value() == 1;
          });
      // 不用 read() 轮询，避免读请求自行回源掩盖漏消费。先核对两层缓存和持久化位点，
      // 再经真实的缓存入口读取一次，确保用户看到的名称同样已更新。
      await(() -> !before.equals(version(id)) && warmed(id, fresh));
      await(() -> !position.equals(checkpoint()));
      assertEquals(fresh, read(id).getName());
      probe.restored(1);
      snapshot("recovery");
    } finally {
      jdbc.update("DELETE FROM tb_shop WHERE id=?", id);
    }
  }

  // 真实断连时间可能比 Prometheus 的抓取间隔更短，只记录启用与连接两个状态。
  // 实验面板会按顺序延长展示时间，不将重放样本混入应用实例的实时指标或用于计算停机时长。
  private void snapshot(String phase) {
    System.out.printf(
        "CDC_SAMPLE %s enabled=%s connected=%s%n",
        phase,
        metrics.get("citylens.cdc.enabled").gauge().value(),
        metrics.get("citylens.cdc.connected").gauge().value());
  }

  private boolean warmed(long id, String name) {
    String key = "cache:shop:" + id;
    String raw = redis.opsForValue().get(key);
    CacheSnapshot snapshot = shared.get(key, version(id));
    return raw != null && raw.contains(name) && snapshot != null && snapshot.json.contains(name);
  }

  private String checkpoint() {
    // 文件轮换后偏移量会从较小的值重新开始，因此同时记录 binlog 文件名与偏移量。
    return jdbc.queryForObject(
        "SELECT MAX(CONCAT(binlog_file, ':', binlog_offset)) FROM tb_cache_cdc_checkpoint"
            + " WHERE destination='example'",
        String.class);
  }

  private Shop read(long id) {
    return cache.queryWithMutex(
        "cache:shop:",
        id,
        Shop.class,
        key ->
            jdbc
                .query(
                    "SELECT id,name FROM tb_shop WHERE id=?",
                    (rs, row) -> new Shop().setId(rs.getLong(1)).setName(rs.getString(2)),
                    key)
                .stream()
                .findFirst()
                .orElse(null),
        20L,
        TimeUnit.MINUTES);
  }

  private String version(long id) {
    return revision("cache:shop:" + id);
  }

  private String revision(String key) {
    String raw = redis.opsForValue().get(key + ":version");
    return raw == null ? "0" : raw;
  }

  private static void await(BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(100);
    }
    assertTrue(condition.getAsBoolean(), "Real Canal CDC did not converge within 30 seconds");
  }
}
