package com.citylens.analytics;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.citylens.FaultProbe;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import com.citylens.service.IBehaviorAggregationService;
import com.citylens.service.IShopHeatService;
import com.citylens.service.IVoucherService;
import com.citylens.service.impl.BehaviorJournalServiceImpl;
import com.citylens.service.impl.OutboxRelayServiceImpl;
import com.citylens.service.impl.VoucherOrderServiceImpl;
import com.citylens.utils.UserHolder;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.client.RestTestClient;
import tools.jackson.databind.ObjectMapper;

// Boot 4 将 HTTP 测试客户端独立成模块，随机端口测试通过下方注解显式启用 RestTestClient。
// 请求仍经真实服务和拦截器到达店铺接口，防止直接调用业务方法漏测 HTTP 浏览事件的采集。
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citylens.reliability.scheduling-enabled=false",
      "citylens.mq.enabled=false",
      "citylens.analytics.enabled=true",
      "citylens.analytics.group=citylens-integration-heat"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class KafkaBehaviorIntegrationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired KafkaBehaviorTransport transport;
  @Autowired BehaviorJournalServiceImpl journal;
  @Autowired OutboxRelayServiceImpl relay;
  @Autowired VoucherOrderServiceImpl orders;
  @Autowired IVoucherService vouchers;
  @Autowired ShopHeatController ranking;
  @Autowired IShopHeatService heat;
  @Autowired RestTestClient http;
  @Autowired IBehaviorAggregationService aggregation;
  @Autowired com.citylens.service.IActivityService activity;
  @Autowired org.springframework.transaction.support.TransactionTemplate tx;
  @Autowired ObjectMapper json;

  @Value("${citylens.analytics.bootstrap-servers:127.0.0.1:9092}")
  private String servers;

  @Value("${citylens.analytics.topic:CityLensShopBehavior}")
  private String topic;

  private static final long SKU = 917001;
  private static final long USER = 917002;

  @BeforeEach
  void guard() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
  }

  private static void await(BooleanSupplier check) throws InterruptedException {
    long until = System.currentTimeMillis() + 30000;
    while (System.currentTimeMillis() < until) {
      if (check.getAsBoolean()) {
        return;
      }
      Thread.sleep(100);
    }
    fail("真实 Kafka 消费未在 30 秒内完成");
  }

  @Test
  void redriveSkipsLockedEventsAndOnlyRequeuesMissingAcknowledgements() {
    String locked = UUID.randomUUID().toString();
    String missing = UUID.randomUUID().toString();
    String received = UUID.randomUUID().toString();
    String state = "SELECT state FROM tb_behavior_outbox WHERE event_id=?";
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      for (String id : List.of(locked, missing, received)) {
        jdbc.update(
            "INSERT INTO tb_behavior_outbox(event_id,shop_id,payload,state,sent_at)"
                + " VALUES(?,1,'{}','SENT','2000-01-01')",
            id);
      }
      jdbc.update(
          "INSERT INTO tb_behavior_event(event_id,shop_id,action,occurred_at_ms,bucket_ms)"
              + " VALUES(?,1,'VISIT',1,0)",
          received);
      tx.executeWithoutResult(
          holder -> {
            jdbc.queryForObject(state + " FOR UPDATE", String.class, locked);
            var attempt =
                workers.submit(
                    () ->
                        tx.executeWithoutResult(
                            status -> {
                              journal.redriveMissingAnalyticsEvents();
                              assertEquals(
                                  "SENT", jdbc.queryForObject(state, String.class, locked));
                              assertEquals(
                                  "PENDING", jdbc.queryForObject(state, String.class, missing));
                              assertEquals(
                                  "SENT", jdbc.queryForObject(state, String.class, received));
                              status.setRollbackOnly();
                            }));
            assertDoesNotThrow(() -> attempt.get(5, TimeUnit.SECONDS));
          });
    } finally {
      jdbc.update("DELETE FROM tb_behavior_event WHERE event_id=?", received);
      jdbc.update(
          "DELETE FROM tb_behavior_outbox WHERE event_id IN (?,?,?)", locked, missing, received);
    }
  }

  @Test
  void realKafkaRedeliveryIsIdempotentAndHttpVisitIsCollected() throws Exception {
    BehaviorEvent event =
        new BehaviorEvent(
            "real-kafka-" + System.nanoTime(), 1, USER, "VISIT", System.currentTimeMillis());
    for (int i = 0; i < 5; i++) {
      transport.publishAndAwaitAcknowledgement(event);
    }
    await(
        () ->
            jdbc.queryForObject(
                    "SELECT COUNT(*) FROM tb_behavior_event WHERE event_id=?",
                    Long.class,
                    event.getEventId())
                == 1);
    // 保留原构造器模拟历史消息，确认按第一版存储，不给旧数据补造来源或业务对象。
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_behavior_event WHERE event_id=? AND schema_version=1"
                + " AND source IS NULL AND object_id IS NULL AND visitor_id IS NULL",
            Integer.class,
            event.getEventId()));
    // 只观察本店通过新采集路径发出的匿名浏览，避免其他测试遗留的第一版事件误使断言通过。
    String visits =
        "SELECT COUNT(*) FROM tb_behavior_event WHERE action='VISIT' AND user_id IS NULL"
            + " AND shop_id=1 AND schema_version=2 AND source='SHOP' AND object_id=1";
    long before = jdbc.queryForObject(visits, Long.class);
    http.get().uri("/shop/1").exchange().expectStatus().isOk();
    await(() -> jdbc.queryForObject(visits, Long.class) > before);
    heat.refresh();
    // 新客户端将状态码断言和响应体读取分开，先确认热榜接口成功，再核对原来的 UV 字段。
    String rankingJson =
        http.get()
            .uri("/shop/hot-ranking?windowMinutes=5")
            .exchange()
            .expectStatus()
            .isOk()
            .returnResult(String.class)
            .getResponseBody();
    assertTrue(rankingJson.contains("logged_uv"));
  }

  @Test
  void orderAndMockPaymentReachKafkaThroughDurableAnalyticsOutbox() throws Exception {
    jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", SKU);
    jdbc.update("DELETE FROM tb_voucher WHERE id=?", SKU);
    jdbc.update(
        "INSERT INTO "
            + "tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(?,1,'kafka-test','rules',100,200,0,1)",
        SKU);
    UserDTO user = new UserDTO();
    user.setId(USER);
    UserHolder.saveUser(user);
    long id;
    try {
      id = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
      assertTrue(orders.payMockOrder(id, 100L).getSuccess());
    } finally {
      UserHolder.removeUser();
    }
    relay.relayOutboxBatch();
    journal.relayAnalyticsOutboxBatch();
    await(
        () ->
            jdbc.queryForObject(
                    "SELECT COUNT(*) FROM tb_behavior_event WHERE event_id IN (SELECT "
                        + "CONCAT('order:',id) FROM tb_business_outbox WHERE aggregate_id=? AND "
                        + "kind IN ('ORDER_CREATED','ORDER_PAID'))",
                    Long.class,
                    id)
                == 2);
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_behavior_outbox WHERE event_id IN (SELECT "
                + "CONCAT('order:',id) FROM tb_business_outbox WHERE aggregate_id=? AND "
                + "kind='ORDER_CREATED') AND state='SENT'",
            Long.class,
            id));
    journal.relayAnalyticsOutboxBatch();
    // 新版本事件的对象是业务订单，不是 Outbox 主键。创建和支付各有自己的事件号，但指向同一订单。
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(DISTINCT action) FROM tb_behavior_event WHERE object_id=? AND user_id=?"
                + " AND schema_version=2 AND source='ORDINARY' AND shop_id=1"
                + " AND action IN ('ORDER','PAID')",
            Integer.class,
            id,
            USER));
    assertEquals(
        2L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_behavior_event WHERE event_id IN (SELECT "
                + "CONCAT('order:',id) FROM tb_business_outbox WHERE aggregate_id=? AND "
                + "kind IN ('ORDER_CREATED','ORDER_PAID'))",
            Long.class,
            id));
  }

  @Test
  void paidSeckillCountsOnlyCommittedOrdersAndPaymentsEvenAfterKafkaReplay() throws Exception {
    // 专用店铺只用于隔离统计桶。由数据库分配新的券编号，避免与普通券用例及历史测试样本共用库存。
    long base = ThreadLocalRandom.current().nextLong(7100000000000L, 7900000000000L);
    long shop = base + 10;
    Voucher voucher =
        new Voucher()
            .setShopId(shop)
            .setTitle("秒杀统计测试券")
            .setRules("仅本次测试使用")
            .setPayValue(100L)
            .setActualValue(200L)
            .setType(1)
            .setStatus(1);
    assertTrue(vouchers.save(voucher));
    long sku = voucher.getId();
    try {
      jdbc.update(
          "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time)"
              + " VALUES(?,2,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(HOUR,1,NOW()))",
          sku);
      // 从资格已经持久化的节点开始。四人各有一条预约，只有两张真实库存。
      VoucherOrder queued = reserve(sku, base);
      VoucherOrder failed = reserve(sku, base + 1);
      VoucherOrder unpaid = reserve(sku, base + 2);
      VoucherOrder paid = reserve(sku, base + 3);
      orders.persistSeckill(unpaid);
      orders.persistSeckill(paid);
      IllegalStateException failure =
          assertThrows(IllegalStateException.class, () -> orders.persistSeckill(failed));
      assertTrue(failure.getMessage().contains("库存不足"));
      // 履约消息重发不能再写建单事件。付款接口重复返回成功也只能有一条支付事件。
      orders.persistSeckill(paid);
      UserDTO buyer = new UserDTO();
      buyer.setId(paid.getUserId());
      UserHolder.saveUser(buyer);
      try {
        assertTrue(orders.payMockOrder(paid.getId(), 100L).getSuccess());
        assertTrue(orders.payMockOrder(paid.getId(), 100L).getSuccess());
      } finally {
        UserHolder.removeUser();
      }
      assertEquals(1, orders.getById(unpaid.getId()).getStatus());
      assertEquals(2, orders.getById(paid.getId()).getStatus());
      assertEquals(
          0,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_voucher_order WHERE id IN (?,?)",
              Integer.class,
              queued.getId(),
              failed.getId()));

      // 先确认建单事务只留下两条创建、一条支付任务，再实际投递业务 Outbox、分析 Outbox 和 Kafka。
      assertEquals(
          3,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_business_outbox WHERE aggregate_id BETWEEN ? AND ?"
                  + " AND kind IN ('ORDER_CREATED','ORDER_PAID')",
              Integer.class,
              base,
              base + 3));
      await(
          () -> {
            relay.relayOutboxBatch();
            journal.relayAnalyticsOutboxBatch();
            return jdbc.queryForObject(
                    "SELECT COUNT(*) FROM tb_behavior_event WHERE shop_id=? AND source='SECKILL'",
                    Integer.class,
                    shop)
                == 3;
          });
      assertSeckillCounts(shop, queued, failed, unpaid, paid);
      List<String> payloads =
          jdbc.queryForList(
              "SELECT payload FROM tb_behavior_outbox WHERE shop_id=? AND state='SENT'",
              String.class,
              shop);
      assertEquals(3, payloads.size());
      for (String payload : payloads) {
        transport.publishAndAwaitAcknowledgement(json.readValue(payload, BehaviorEvent.class));
      }
      // 同店铺的消息按同一分区顺序消费。等待最后的浏览事件落库，确认重放已处理完再核对计数。
      String marker = "seckill-replay-" + base;
      transport.publishAndAwaitAcknowledgement(
          BehaviorEvent.current(
              marker, shop, null, "VISIT", System.currentTimeMillis(), "SHOP", shop, null));
      await(
          () ->
              jdbc.queryForObject(
                      "SELECT COUNT(*) FROM tb_behavior_event WHERE event_id=?",
                      Integer.class,
                      marker)
                  == 1);
      assertSeckillCounts(shop, queued, failed, unpaid, paid);
    } finally {
      cleanSeckillSample(sku, base, shop);
    }
  }

  private VoucherOrder reserve(long sku, long id) {
    long buyer = id + 100;
    jdbc.update(
        "INSERT INTO tb_seckill_reservation(order_id,voucher_id,user_id,state)"
            + " VALUES(?,?,?,'PROCESSING')",
        id,
        sku,
        buyer);
    return new VoucherOrder().setId(id).setVoucherId(sku).setUserId(buyer);
  }

  private void assertSeckillCounts(
      long shop, VoucherOrder queued, VoucherOrder failed, VoucherOrder unpaid, VoucherOrder paid) {
    // 核对每个业务对象的明细，也核对跨分钟的总量，防止仅靠明细去重却重复累加统计桶。
    String actions =
        "SELECT action FROM tb_behavior_event WHERE object_id=? AND shop_id=?"
            + " AND schema_version=2 AND source='SECKILL' ORDER BY action";
    assertTrue(jdbc.queryForList(actions, String.class, queued.getId(), shop).isEmpty());
    assertTrue(jdbc.queryForList(actions, String.class, failed.getId(), shop).isEmpty());
    assertEquals(List.of("ORDER"), jdbc.queryForList(actions, String.class, unpaid.getId(), shop));
    assertEquals(
        List.of("ORDER", "PAID"), jdbc.queryForList(actions, String.class, paid.getId(), shop));
    assertEquals(
        2L,
        jdbc.queryForObject(
            "SELECT SUM(orders) FROM tb_shop_heat_bucket WHERE shop_id=?", Long.class, shop));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT SUM(payments) FROM tb_shop_heat_bucket WHERE shop_id=?", Long.class, shop));
  }

  private void cleanSeckillSample(long sku, long base, long shop) {
    // 异步消费者需要看见已提交的数据，不能用整个测试事务回滚。按本次的店铺、订单和买家编号定向清理。
    jdbc.update("DELETE FROM tb_shop_heat_bucket WHERE shop_id=?", shop);
    jdbc.update("DELETE FROM tb_behavior_event WHERE shop_id=?", shop);
    jdbc.update("DELETE FROM tb_behavior_outbox WHERE shop_id=?", shop);
    jdbc.update(
        "DELETE FROM tb_message_inbox WHERE event_id IN"
            + " (SELECT id FROM tb_business_outbox WHERE aggregate_id BETWEEN ? AND ?)",
        base,
        base + 3);
    jdbc.update(
        "DELETE FROM tb_business_outbox WHERE aggregate_id BETWEEN ? AND ?", base, base + 3);
    jdbc.update(
        "DELETE FROM tb_order_event_history WHERE order_id BETWEEN ? AND ?", base, base + 3);
    jdbc.update("DELETE FROM tb_order_transition WHERE order_id BETWEEN ? AND ?", base, base + 3);
    jdbc.update("DELETE FROM tb_inbox WHERE recipient_id BETWEEN ? AND ?", base + 100, base + 103);
    jdbc.update(
        "DELETE FROM tb_inbox_lock WHERE recipient_id BETWEEN ? AND ?", base + 100, base + 103);
    jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_seckill_reservation WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_voucher WHERE id=?", sku);
  }

  @Test
  void duplicateKafkaRecordDoesNotInflateHeatOrBlockNextEvent() throws Exception {
    // 只用本次独立店铺的统计桶。两次投递同一笔订单创建事件，后面紧跟该订单的支付事件。
    // 两种动作按发生时间进入同一分钟，最终应分别贡献一次。单看明细唯一键无法发现统计桶重复累加。
    long shop = ThreadLocalRandom.current().nextLong(600000000000L, 690000000000L);
    long order = shop + 1;
    long now = System.currentTimeMillis();
    String id = UUID.randomUUID().toString();
    String created =
        json.writeValueAsString(
            BehaviorEvent.current(id, shop, USER, "ORDER", now, "ORDINARY", order, null));
    String paid =
        json.writeValueAsString(
            BehaviorEvent.current(id + "-paid", shop, USER, "PAID", now, "ORDINARY", order, null));
    try (var producer =
        new KafkaProducer<String, String>(
            Map.of("bootstrap.servers", servers, "acks", "all", "max.block.ms", 5000),
            new StringSerializer(),
            new StringSerializer())) {
      RecordMetadata first = send(producer, shop, created);
      await(() -> recorded(id));
      // 首次已提交再原样重发。确认同一分区出现了新的物理位点，排除生产端重试去重导致的假通过。
      var probe = FaultProbe.start("kafka");
      RecordMetadata duplicate = send(producer, shop, created);
      assertEquals(first.partition(), duplicate.partition());
      assertTrue(duplicate.offset() > first.offset());
      probe.detected();

      // 消费者按分区顺序处理。支付明细已落库，才有依据检查前面的重复记录是否已被正常跳过。
      RecordMetadata tail = send(producer, shop, paid);
      assertEquals(duplicate.partition(), tail.partition());
      assertTrue(tail.offset() > duplicate.offset());
      await(() -> recorded(id + "-paid"));
      assertEquals(
          List.of("ORDER", "PAID"),
          jdbc.queryForList(
              "SELECT action FROM tb_behavior_event WHERE shop_id=? AND object_id=?"
                  + " ORDER BY action",
              String.class,
              shop,
              order));
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_shop_heat_bucket WHERE shop_id=?"
                  + " AND orders=1 AND payments=1",
              Integer.class,
              shop));
      // 同号同内容属于安全重放。若误把第二条隔离，统计也可能恰好正确，故额外检查原始消息位点。
      assertEquals(
          0,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_behavior_failure WHERE topic=? AND partition_id=?"
                  + " AND message_offset=?",
              Integer.class,
              duplicate.topic(),
              duplicate.partition(),
              duplicate.offset()));
      probe.restored(0);
    } finally {
      // 只清理本轮成功数据，不重置消费组位点，不删除主题或异常记录。
      jdbc.update("DELETE FROM tb_shop_heat_bucket WHERE shop_id=?", shop);
      jdbc.update("DELETE FROM tb_behavior_event WHERE shop_id=?", shop);
    }
  }

  private boolean recorded(String id) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_behavior_event WHERE event_id=?", Integer.class, id)
        == 1;
  }

  @Test
  void replayConflictAndBrokenJsonAreIsolatedByBrokerCoordinates() throws Exception {
    // 独立店铺编号只用于分析表，避免现有访问量或其他用例影响计数。所有消息发往同一个分区，
    // 末尾正常消息成功落库才能证明前面的坏消息未阻塞后续消费。
    long shop = ThreadLocalRandom.current().nextLong(900000000000L, 990000000000L);
    long time = System.currentTimeMillis();
    String id = UUID.randomUUID().toString();
    String visitor = "0731528789abcdef0731528789abcdef";
    String valid =
        json.writeValueAsString(
            BehaviorEvent.current(id, shop, null, "VISIT", time, "SHOP", shop, visitor));
    String extended = valid.substring(0, valid.length() - 1) + ",\"futureField\":42}";
    String conflict = valid.replace(visitor, "abcdef0731528789abcdef0731528789");
    String broken = "{\"eventId\":\"" + id + "-damaged\",";
    String last =
        json.writeValueAsString(new BehaviorEvent(id + "-last", shop, null, "VISIT", time));
    try (var producer =
        new KafkaProducer<String, String>(
            Map.of("bootstrap.servers", servers, "acks", "all", "max.block.ms", 5000),
            new StringSerializer(),
            new StringSerializer())) {
      RecordMetadata first = send(producer, shop, valid);
      try {
        send(producer, shop, extended);
        send(producer, shop, valid);
        RecordMetadata changed = send(producer, shop, conflict);
        RecordMetadata damaged = send(producer, shop, broken);
        RecordMetadata tail = send(producer, shop, last);
        await(
            () ->
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM tb_behavior_event WHERE event_id=?",
                        Long.class,
                        id + "-last")
                    == 1);
        // 只有访客标识冲突和 JSON 截断两条记录被隔离。额外兼容字段及普通重发都不属于失败。
        assertFailure(changed, conflict);
        assertFailure(damaged, broken);
        assertEquals(
            2,
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM tb_behavior_failure WHERE topic=? AND partition_id=?"
                    + " AND message_offset BETWEEN ? AND ?",
                Integer.class,
                topic,
                first.partition(),
                first.offset(),
                tail.offset()));
        assertEquals(
            visitor,
            jdbc.queryForObject(
                "SELECT visitor_id FROM tb_behavior_event WHERE event_id=?", String.class, id));
        replayFromOffset(first);
        assertEquals(
            2,
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM tb_behavior_event WHERE shop_id=?", Integer.class, shop));
        assertEquals(
            2L,
            jdbc.queryForObject(
                "SELECT SUM(visits) FROM tb_shop_heat_bucket WHERE shop_id=?", Long.class, shop));
      } finally {
        // 只删除本轮专有的隔离样本和统计行，不清空共享主题，也不更改正在运行的消费组位点。
        jdbc.update(
            "DELETE FROM tb_behavior_failure WHERE topic=? AND partition_id=?"
                + " AND message_offset>=? AND payload IN (?,?)",
            topic,
            first.partition(),
            first.offset(),
            conflict,
            broken);
        jdbc.update("DELETE FROM tb_behavior_event WHERE shop_id=?", shop);
        jdbc.update("DELETE FROM tb_shop_heat_bucket WHERE shop_id=?", shop);
      }
    }
  }

  private RecordMetadata send(KafkaProducer<String, String> producer, long shop, String payload)
      throws Exception {
    return producer
        .send(new ProducerRecord<>(topic, 0, Long.toString(shop), payload))
        .get(15, TimeUnit.SECONDS);
  }

  private void assertFailure(RecordMetadata record, String payload) {
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_behavior_failure WHERE topic=? AND partition_id=?"
                + " AND message_offset=? AND payload=? AND LENGTH(reason)>0",
            Integer.class,
            record.topic(),
            record.partition(),
            record.offset(),
            payload));
  }

  @Test
  void interactionsReachKafkaOnlyAfterCommitAndDoNotCreateEmptyRankingRows() throws Exception {
    // 真实投递前回滚一次，验证未提交的业务没有分析副作用。使用独立门店，避免污染原热榜。
    long shop = ThreadLocalRandom.current().nextLong(800000000000L, 890000000000L);
    String key = Long.toString(shop);
    tx.executeWithoutResult(
        status -> {
          activity.record("COMMENT", shop, USER, shop, key);
          status.setRollbackOnly();
        });
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_behavior_outbox WHERE shop_id=?", Integer.class, shop));
    try {
      tx.executeWithoutResult(
          status -> {
            for (String action : List.of("LIKE", "COMMENT", "CLAIM", "USE", "REFUND")) {
              activity.record(action, shop, USER, shop, key);
            }
          });
      await(
          () -> {
            journal.relayAnalyticsOutboxBatch();
            return jdbc.queryForObject(
                    "SELECT COUNT(*) FROM tb_behavior_event WHERE shop_id=?", Integer.class, shop)
                == 5;
          });
      assertEquals(
          0,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_shop_heat_bucket WHERE shop_id=?", Integer.class, shop));
    } finally {
      jdbc.update("DELETE FROM tb_behavior_event WHERE shop_id=?", shop);
      jdbc.update("DELETE FROM tb_behavior_outbox WHERE shop_id=?", shop);
    }
  }

  private void replayFromOffset(RecordMetadata record) {
    // 手动分配分区并定位到首条记录，不加入业务消费组。读取 Kafka 实际保存的报文，再走同一聚合入口。
    TopicPartition partition = new TopicPartition(record.topic(), record.partition());
    try (var consumer =
        new KafkaConsumer<String, String>(
            Map.of("bootstrap.servers", servers, "enable.auto.commit", false),
            new StringDeserializer(),
            new StringDeserializer())) {
      consumer.assign(List.of(partition));
      consumer.seek(partition, record.offset());
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
      while (System.nanoTime() < until) {
        for (var received : consumer.poll(Duration.ofSeconds(1))) {
          assertEquals(record.offset(), received.offset());
          aggregation.accept(json.readValue(received.value(), BehaviorEvent.class));
          return;
        }
      }
      fail("未能按 Kafka 原始位点读回首条测试消息");
    }
  }
}
