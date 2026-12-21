package com.citylens.load;

import static com.citylens.service.impl.SeckillServiceImpl.GROUP;
import static com.citylens.service.impl.SeckillServiceImpl.STREAM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.citylens.load.SeckillTraffic.Buyer;
import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.messaging.BusinessEvent;
import com.citylens.messaging.RocketMqTransport;
import com.citylens.reliability.RedisScripts;
import com.citylens.service.ISeckillService;
import com.citylens.utils.RedisConstants;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 仅供独立 Docker 测试栈显式运行。保留应用默认限流、定时投递与真实 Broker。 */
@EnabledIfEnvironmentVariable(named = "CITYLENS_LOAD_TEST", matches = "true")
@EnabledIfEnvironmentVariable(
    named = "SPRING_DATASOURCE_URL",
    matches = "jdbc:mysql://mysql:3306/citylens_optimization_test[?].*")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "server.address=127.0.0.1",
      "citylens.reliability.scheduling-enabled=true",
      "citylens.mq.enabled=true",
      "citylens.mq.seckill-enabled=true",
      "citylens.analytics.enabled=true"
    })
class SeckillLoadIT {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private ISeckillService service;
  @Autowired private BusinessOutboxMapper outbox;
  @Autowired private RocketMqTransport rocket;
  @Autowired private MeterRegistry meters;

  @Value("${local.server.port}")
  private int port;

  private record Round(int users, int repeats, int clients, int stock, boolean allowLimit) {}

  @Test
  @Timeout(value = 16, unit = TimeUnit.MINUTES)
  void reconcileEveryClaim() throws Exception {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    long base = ThreadLocalRandom.current().nextLong(1_000_000L, 8_000_000L) * 10_000L;
    List<Buyer> buyers = seedBuyers(base, 10_000);
    List<Round> rounds =
        List.of(
            new Round(1, 1024, 256, 1, true),
            new Round(10_000, 1, 512, 256, true),
            new Round(128, 64, 512, 160, true),
            new Round(384, 32, 384, 128, true),
            new Round(800, 1, 200, 200, false),
            new Round(10_000, 1, 512, 1000, true));
    try (HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .build()) {
      var traffic = new SeckillTraffic(client, port);
      long sku = base;
      for (Round round : rounds) {
        exercise(++sku, round, traffic, buyers.subList(0, round.users()));
      }
    }
  }

  private List<Buyer> seedBuyers(long base, int count) {
    // 不通过短信发码，也不绕过请求拦截器。仅在专用库准备合成账号与短期会话。
    List<Buyer> buyers = new ArrayList<>();
    for (int i = 0; i < count; i += 250) {
      List<Object> params = new ArrayList<>();
      int end = Math.min(i + 250, count);
      for (int j = i; j < end; j++) {
        long id = base + j;
        buyers.add(new Buyer(id, UUID.randomUUID().toString()));
        params.add(id);
        params.add("L" + Long.toString(id, 36));
      }
      jdbc.update(
          "INSERT INTO tb_user(id,phone,nick_name) VALUES "
              + String.join(",", Collections.nCopies(end - i, "(?,?,'load')")),
          params.toArray());
      List<Buyer> batch = buyers.subList(i, end);
      redis.executePipelined(
          (RedisCallback<Object>)
              connection -> {
                for (Buyer buyer : batch) {
                  byte[] key = bytes(RedisConstants.LOGIN_USER_KEY + buyer.token());
                  connection
                      .hashCommands()
                      .hSet(key, bytes("id"), bytes(Long.toString(buyer.user())));
                  connection.keyCommands().expire(key, 1800);
                }
                return null;
              });
    }
    return buyers;
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private void exercise(long sku, Round round, SeckillTraffic traffic, List<Buyer> buyers)
      throws Exception {
    jdbc.update(
        "INSERT INTO tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status)"
            + " VALUES(?,1,'load','load',0,100,1,1)",
        sku);
    jdbc.update(
        "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time)"
            + " VALUES(?,?,TIMESTAMPADD(DAY,-1,NOW()),TIMESTAMPADD(DAY,1,NOW()))",
        sku,
        round.stock());
    jdbc.update(
        "INSERT INTO tb_seckill_activity(voucher_id,total_stock) VALUES(?,?)", sku, round.stock());
    assertTrue(service.publishActivity(sku).getSuccess());
    // 上一轮的全局和个人限流窗口必须已结束。
    Thread.sleep(1100);
    Map<Long, Long> accepted =
        traffic.burst(
            sku, buyers, round.repeats(), round.clients(), round.stock(), round.allowLimit());
    awaitSettlement(sku, round.stock(), accepted.size());
    verifyStream(sku, accepted);
    var ledger = new SeckillLedger(jdbc, redis);
    ledger.verify(sku, round.stock(), accepted);
    int replayed = repeatFulfillment(sku);
    assertEquals(2 * Math.min(16, accepted.size()), replayed);
    ledger.verify(sku, round.stock(), accepted);
    System.out.printf(
        "VERIFIED sku=%d unique=%d remaining=%d mq=%d kafka=%d mqReplay=%d%n",
        sku,
        accepted.size(),
        round.stock() - accepted.size(),
        2 * accepted.size(),
        2 * accepted.size(),
        replayed);
  }

  private void awaitSettlement(long sku, int stock, int accepted) throws InterruptedException {
    // 每次以一个 SQL 快照同时读订单数和余量。只观察正常调度，压测端不代替生产者急速刷队列。
    long start = System.nanoTime();
    long orderMillis = -1;
    int sample = 0;
    while (System.nanoTime() - start < Duration.ofMinutes(4).toNanos()) {
      Map<String, Object> row =
          jdbc.queryForMap(
              """
              SELECT s.stock,
                (SELECT COUNT(*) FROM tb_voucher_order o
                  WHERE o.voucher_id=s.voucher_id) AS orders,
                (SELECT COUNT(*) FROM tb_behavior_event e
                  JOIN tb_behavior_outbox b ON b.event_id=e.event_id AND b.state='SENT'
                  JOIN tb_voucher_order o ON o.id=e.object_id AND o.voucher_id=s.voucher_id
                  WHERE e.source='SECKILL' AND e.action IN ('ORDER','CLAIM')) AS events
              FROM tb_seckill_voucher s WHERE s.voucher_id=?
              """,
              sku);
      long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      int orders = ((Number) row.get("orders")).intValue();
      int left = ((Number) row.get("stock")).intValue();
      int events = ((Number) row.get("events")).intValue();
      assertTrue(left >= 0 && orders <= accepted, "落库超卖");
      assertEquals(stock, left + orders, "库存守恒");
      if (orders == accepted && orderMillis < 0) {
        orderMillis = millis;
      }
      if (sample++ % 40 == 0) {
        System.out.printf("DRAIN sku=%d ms=%d orders=%d events=%d%n", sku, millis, orders, events);
      }
      if (orders == accepted && events >= accepted * 2) {
        System.out.printf("SETTLED sku=%d orderMs=%d kafkaMs=%d%n", sku, orderMillis, millis);
        return;
      }
      Thread.sleep(250);
    }
    fail("异步链路未在 4 分钟内完成，请核对预约、Outbox、消费回执与隔离表");
  }

  private void verifyStream(long sku, Map<Long, Long> accepted) {
    assertEquals(0L, redis.opsForStream().pending(STREAM, GROUP).getTotalPendingMessages());
    assertEquals(0L, redis.execute(RedisScripts.number("stream-lag.lua"), List.of(STREAM), GROUP));
    Map<Long, Long> streamed = new HashMap<>();
    for (var record : redis.opsForStream().range(STREAM, Range.unbounded())) {
      var fields = record.getValue();
      if (Long.toString(sku).equals(fields.get("voucherId"))) {
        long user = Long.parseLong(fields.get("userId").toString());
        long order = Long.parseLong(fields.get("id").toString());
        assertTrue(streamed.put(user, order) == null, "同一用户写入多条受理消息");
      }
    }
    assertEquals(accepted, streamed, "HTTP 受理与 Stream 不一致");
    List<Object> states =
        redis.executePipelined(
            (RedisCallback<Object>)
                connection -> {
                  for (long order : accepted.values()) {
                    connection
                        .hashCommands()
                        .hGet(bytes("seckill:request:" + order), bytes("state"));
                  }
                  return null;
                });
    assertEquals(accepted.size(), states.size());
    assertTrue(states.stream().allMatch("SUCCESS"::equals), "展示状态尚未同步");
  }

  private int repeatFulfillment(long sku) throws InterruptedException {
    List<Long> events =
        jdbc.queryForList(
            "SELECT f.id FROM tb_business_outbox f JOIN tb_voucher_order o ON o.id=f.aggregate_id"
                + " WHERE o.voucher_id=? AND f.kind='SECKILL_FULFILL' ORDER BY f.id LIMIT 16",
            Long.class,
            sku);
    var duplicate =
        meters.counter("citylens.mq.consumptions", "group", "fulfillment", "result", "duplicate");
    double before = duplicate.count();
    for (long id : events) {
      var event = BusinessEvent.from(outbox.selectEventById(id));
      rocket.publish(event);
      rocket.publish(event);
    }
    int expected = events.size() * 2;
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (duplicate.count() - before < expected && System.nanoTime() < deadline) {
      Thread.sleep(100);
    }
    assertTrue(duplicate.count() - before >= expected, "重复消息未经过消费去重");
    return expected;
  }
}
