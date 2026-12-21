package com.citylens.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.FaultProbe;
import com.citylens.dto.Result;
import com.citylens.entity.Shop;
import com.citylens.entity.Voucher;
import com.citylens.service.IVoucherService;
import com.citylens.utils.CacheClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.client.RestTestClient;

// Boot 4 将 HTTP 测试客户端独立成模块，随机端口测试通过下方注解显式启用 RestTestClient。
// 保持真实 Actuator 端点和权限拦截链，使用 expectStatus 分别验证合法凭据和越权请求。
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"citylens.reliability.scheduling-enabled=false", "citylens.cdc.enabled=false"})
class CacheLayersIntegrationTest {
  @Autowired StringRedisTemplate redis;
  @Autowired JdbcTemplate jdbc;
  @Autowired MemcacheStore shared;
  @Autowired CacheClient serviceCache;
  @Autowired RestTestClient http;
  @Autowired IVoucherService vouchers;
  private CacheClient cache;
  private SimpleMeterRegistry registry;
  private String prefix;

  @BeforeEach
  void init() throws InterruptedException {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    prefix = "test:layers:" + UUID.randomUUID() + ":";
    cache = new CacheClient(redis, shared);
    registry = new SimpleMeterRegistry();
    cache.bindMetrics(registry);
    // 先读取刚绑定的独立计数器，再允许测试发起请求，防止首次突发访问没有零值基线。
    assertEquals(
        0.0,
        registry
            .get("citylens.cache.requests")
            .tags("layer", "jvm", "result", "hit")
            .counter()
            .count());
    // A previous context may have just closed its client. Wait for this client's
    // real connection before asserting short TTLs or cross-client cache hits.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!shared.put(
        prefix + "ready", "0", new CacheSnapshot("{}", System.currentTimeMillis() + 10000, true))) {
      assertTrue(System.nanoTime() < deadline, "隔离 Memcache 未在 5 秒内就绪");
      Thread.sleep(100);
    }
  }

  @AfterEach
  void close() {
    cache.close();
    registry.close();
  }

  private Shop shop(String name) {
    Shop s = new Shop();
    s.setId(1L);
    s.setName(name);
    return s;
  }

  private Shop read(CacheClient client, AtomicInteger loads) {
    return client.queryWithMutex(
        prefix,
        1L,
        Shop.class,
        id -> {
          loads.incrementAndGet();
          return shop("database");
        },
        1L,
        TimeUnit.MINUTES);
  }

  @Test
  void invalidatedShopRebuildsFromMysqlOnceAndWarmsBothSharedLayers() {
    // 此测试上下文关闭 Canal，单独观察缓存失效后的读取重建，不让后台预热替代首次回源。
    String old = "cache-before-" + UUID.randomUUID();
    String fresh = "cache-after-" + UUID.randomUUID();
    jdbc.update(
        "INSERT INTO tb_shop(name,type_id,images,address,x,y,sold,comments,score)"
            + " VALUES(?,1,'img','test',1,1,1,1,50)",
        old);
    long id = jdbc.queryForObject("SELECT id FROM tb_shop WHERE name=?", Long.class, old);
    String key = "cache:shop:" + id;
    String versionKey = key + ":version";
    AtomicInteger loads = new AtomicInteger();
    try {
      cache.invalidate(key);
      String original = redis.opsForValue().get(versionKey);
      assertNotNull(original);
      assertEquals(old, loadShop(cache, id, loads).getName());
      assertEquals(1, loads.get());
      assertNotNull(shared.get(key, original));
      assertNotNull(redis.opsForValue().get(key));
      assertEquals(1, jdbc.update("UPDATE tb_shop SET name=? WHERE id=?", fresh, id));

      // 精确失效这一家门店。Redis 缓存值应消失，Memcached 的旧版本即使仍在也不能被新版本读到。
      var probe = FaultProbe.start("cache");
      cache.invalidate(key);
      String current = redis.opsForValue().get(versionKey);
      assertNotNull(current);
      assertNotEquals(original, current);
      assertNull(redis.opsForValue().get(key));
      assertNull(shared.get(key, current));
      probe.detected();

      // 首次读取从真实 MySQL 取得新值并回填。换一个没有本地缓存的实例复查，确保共享副本也能复用。
      assertEquals(fresh, loadShop(cache, id, loads).getName());
      assertEquals(2, loads.get());
      String rebuilt = redis.opsForValue().get(key);
      assertNotNull(rebuilt);
      assertTrue(rebuilt.contains(fresh));
      CacheSnapshot snapshot = shared.get(key, current);
      assertNotNull(snapshot);
      assertTrue(snapshot.json.contains(fresh));
      CacheClient peer = new CacheClient(redis, shared);
      try {
        assertEquals(fresh, loadShop(peer, id, loads).getName());
        assertEquals(2, loads.get(), "预热一次、故障后回源一次，其他实例不能重复查库");
        probe.restored(1);
      } finally {
        peer.close();
      }
    } finally {
      cache.invalidate(key);
      jdbc.update("DELETE FROM tb_shop WHERE id=?", id);
    }
  }

  private Shop loadShop(CacheClient client, long id, AtomicInteger loads) {
    return client.queryWithMutex(
        "cache:shop:",
        id,
        Shop.class,
        shopId -> {
          loads.incrementAndGet();
          return jdbc.queryForObject(
              "SELECT id,name FROM tb_shop WHERE id=?",
              (rs, row) -> new Shop().setId(rs.getLong("id")).setName(rs.getString("name")),
              shopId);
        },
        1L,
        TimeUnit.MINUTES);
  }

  @Test
  void scopeLocalSharedAndRedisServeImmutableCopies() {
    AtomicInteger loads = new AtomicInteger();
    try (RequestCacheScope scope = RequestCacheScope.open()) {
      read(cache, loads).setName("mutated");
      assertEquals("database", read(cache, loads).getName());
      assertEquals(
          1,
          registry
              .get("citylens.cache.requests")
              .tags("layer", "scope", "result", "hit")
              .counter()
              .count());
    }
    assertEquals("database", read(cache, loads).getName());
    assertEquals(
        1,
        registry
            .get("citylens.cache.requests")
            .tags("layer", "jvm", "result", "hit")
            .counter()
            .count());
    CacheClient peer = new CacheClient(redis, shared);
    SimpleMeterRegistry peerMetrics = new SimpleMeterRegistry();
    peer.bindMetrics(peerMetrics);
    try {
      assertEquals("database", read(peer, loads).getName());
      assertEquals(
          1,
          peerMetrics
              .get("citylens.cache.requests")
              .tags("layer", "memcache", "result", "hit")
              .counter()
              .count());
    } finally {
      peer.close();
      peerMetrics.close();
    }
    CacheClient redisOnly = new CacheClient(redis);
    try {
      assertEquals("database", read(redisOnly, loads).getName());
      assertEquals(1, loads.get());
    } finally {
      redisOnly.close();
    }
  }

  @Test
  void concurrentLoadingCoalescesAndInvalidatedFlightCannotPoisonNewGeneration() throws Exception {
    AtomicInteger loads = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(8);
    CountDownLatch began = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);

    try {
      List<Future<Shop>> reads = new ArrayList<>();
      for (int i = 0; i < 16; i++) {
        reads.add(
            pool.submit(
                () ->
                    cache.queryWithMutex(
                        prefix,
                        1L,
                        Shop.class,
                        id -> {
                          loads.incrementAndGet();
                          try {
                            Thread.sleep(30);
                          } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                          }
                          return shop("old");
                        },
                        1L,
                        TimeUnit.MINUTES)));
      }
      for (Future<Shop> f : reads) {
        assertEquals("old", f.get(5, TimeUnit.SECONDS).getName());
      }
      assertEquals(1, loads.get());
      cache.invalidate(prefix + 1);
      Future<Shop> old =
          pool.submit(
              () ->
                  cache.queryWithMutex(
                      prefix,
                      1L,
                      Shop.class,
                      id -> {
                        began.countDown();
                        try {
                          finish.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                          throw new IllegalStateException(e);
                        }
                        return shop("old");
                      },
                      1L,
                      TimeUnit.MINUTES));
      assertTrue(began.await(3, TimeUnit.SECONDS));
      cache.invalidate(prefix + 1);
      finish.countDown();
      old.get(5, TimeUnit.SECONDS);
      assertNull(redis.opsForValue().get(prefix + 1));
      assertNull(shared.get(prefix + 1, redis.opsForValue().get(prefix + "1:version")));
      assertEquals("database", read(cache, loads).getName());
    } finally {
      finish.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void versionNamespaceRejectsOldSharedValueAndTtlDoesNotExtendSourceLifetime() throws Exception {
    String key = prefix + 1;
    String revision = "0";
    assertTrue(
        shared.put(
            key,
            revision,
            new CacheSnapshot(
                "{\"id\":1,\"name\":\"stale\"}", System.currentTimeMillis() + 200, true)));
    Thread.sleep(260);
    assertNull(shared.get(key, revision));
    assertTrue(
        shared.put(
            key,
            revision,
            new CacheSnapshot("{\"id\":1,\"name\":\"stale\"}", Long.MAX_VALUE, true)));
    cache.invalidate(key);
    AtomicInteger loads = new AtomicInteger();
    assertEquals("database", read(cache, loads).getName());
    assertEquals(1, loads.get());
  }

  @Test
  void ddlNamespaceScanFencesSharedEntriesAndLocalSnapshots() {
    AtomicInteger loads = new AtomicInteger();
    read(cache, loads);
    String before = redis.opsForValue().get(prefix + "1:version");
    cache.invalidatePrefix(prefix);
    assertNotEquals(before, redis.opsForValue().get(prefix + "1:version"));
    assertNull(redis.opsForValue().get(prefix + 1));
    assertEquals("database", read(cache, loads).getName());
    assertEquals(2, loads.get());
  }

  @Test
  void unavailableMemcacheFallsBackWithinBoundAndKeepsRedisData() {
    MemcacheStore broken = new MemcacheStore();
    ReflectionTestUtils.setField(broken, "enabled", true);
    ReflectionTestUtils.setField(broken, "host", "127.0.0.1");
    ReflectionTestUtils.setField(broken, "port", 1);
    ReflectionTestUtils.setField(broken, "timeoutMillis", 40L);
    ReflectionTestUtils.setField(broken, "metrics", registry);
    CacheClient fallback = new CacheClient(redis, broken);
    redis.opsForValue().set(prefix + 1, "{\"id\":1,\"name\":\"redis\"}", 1, TimeUnit.MINUTES);
    try {
      long began = System.nanoTime();
      assertEquals("redis", read(fallback, new AtomicInteger()).getName());
      assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 2000);
      assertEquals(
          1,
          registry
              .get("citylens.memcache.operations")
              .tags("operation", "get", "result", "error")
              .counter()
              .count());
      assertNotNull(redis.opsForValue().get(prefix + 1));
    } finally {
      fallback.close();
      broken.close();
    }
  }

  @Test
  void realActuatorHandlerRequiresDedicatedCredentialOrAdminLogin() {
    http.get().uri("/actuator/prometheus").exchange().expectStatus().isUnauthorized();
    // RestTestClient 为每次请求单独设置认证头，避免上一次的管理员身份意外沿用到匿名请求。
    String monitor = "Bearer " + System.getenv("CITYLENS_MONITOR_TOKEN");
    http.get()
        .uri("/actuator/prometheus")
        .header("Authorization", "Bearer wrong")
        .exchange()
        .expectStatus()
        .isUnauthorized();
    http.get()
        .uri("/actuator/prometheus")
        .header("Authorization", monitor)
        .exchange()
        .expectStatus()
        .isOk();
    http.get()
        .uri("/ops/seckill/tasks")
        .header("Authorization", monitor)
        .exchange()
        .expectStatus()
        .isUnauthorized();
    redis.opsForHash().put("login:token:test-monitor-admin", "id", "1010");
    redis.expire("login:token:test-monitor-admin", 1, TimeUnit.MINUTES);
    try {
      http.get()
          .uri("/actuator/prometheus")
          .header("Authorization", "test-monitor-admin")
          .exchange()
          .expectStatus()
          .isOk();
    } finally {
      redis.delete("login:token:test-monitor-admin");
    }
    http.get().uri("/actuator/health").exchange().expectStatus().isOk();
  }

  @Test
  void voucherMetadataCachesButStockAndWindowRemainLive() {
    long id = 900111;
    jdbc.update(
        "INSERT INTO "
            + "tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(?,1,'metadata','rules',0,100,1,1) ON DUPLICATE KEY UPDATE "
            + "title='metadata',type=1,status=1",
        id);
    jdbc.update(
        "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
            + "VALUES(?,1,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(DAY,1,NOW())) ON "
            + "DUPLICATE KEY UPDATE "
            + "stock=1,begin_time=VALUES(begin_time),end_time=VALUES(end_time)",
        id);
    serviceCache.invalidate("cache:voucher-list:1");
    serviceCache.invalidate("cache:voucher-meta:" + id);
    // 数据库仍有库存时分别模拟未发布、恢复中、暂停和预占售罄；列表不得提前承诺可抢。
    String key = "seckill:activity:" + id;
    String stock = "seckill:stock:" + id;
    redis.delete(key);
    redis.delete(stock);
    assertFalse(find(vouchers.queryVoucherOfShop(1L), id).getOrderable());
    redis.opsForHash().put(key, "begin", String.valueOf(System.currentTimeMillis() - 60000));
    redis.opsForHash().put(key, "end", String.valueOf(System.currentTimeMillis() + 60000));
    redis.opsForValue().set(stock, "1");
    for (String state : new String[] {"PREPARING", "PAUSED"}) {
      redis.opsForHash().put(key, "state", state);
      assertFalse(find(vouchers.queryVoucherOfShop(1L), id).getOrderable());
    }
    redis.opsForHash().put(key, "state", "ACTIVE");
    assertTrue(find(vouchers.queryVoucherOfShop(1L), id).getOrderable());
    redis.opsForValue().set(stock, "0");
    assertFalse(find(vouchers.queryVoucherOfShop(1L), id).getOrderable());
    redis.opsForValue().set(stock, "1");
    redis.opsForHash().put(key, "end", "1");
    assertFalse(find(vouchers.queryVoucherOfShop(1L), id).getOrderable());
    redis.opsForHash().put(key, "end", String.valueOf(System.currentTimeMillis() + 60000));
    // 入口可用也不能覆盖原有数据库库存和时段校验。
    jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=?", id);
    Voucher response = find(vouchers.queryVoucherOfShop(1L), id);
    assertFalse(response.getOrderable());
    assertEquals(0, response.getStock());
    jdbc.update(
        "UPDATE tb_seckill_voucher SET "
            + "stock=5,begin_time=TIMESTAMPADD(DAY,1,NOW()) WHERE voucher_id=?",
        id);
    assertFalse(find(vouchers.queryVoucherOfShop(1L), id).getOrderable());
    redis.delete(key);
    redis.delete(stock);
  }

  @SuppressWarnings("unchecked")
  private Voucher find(Result response, long id) {
    return ((List<Voucher>) response.getData())
        .stream().filter(v -> v.getId() == id).findFirst().get();
  }
}
