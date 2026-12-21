package com.citylens.messaging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.citylens.FaultProbe;
import com.citylens.dto.UserDTO;
import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.service.IBehaviorJournalService;
import com.citylens.service.IBusinessEventService;
import com.citylens.service.impl.BusinessOutboxServiceImpl;
import com.citylens.service.impl.OutboxRelayServiceImpl;
import com.citylens.service.impl.SeckillServiceImpl;
import com.citylens.service.impl.VoucherOrderServiceImpl;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    properties = {
      "citylens.reliability.scheduling-enabled=false",
      "citylens.mq.enabled=true",
      "citylens.mq.seckill-enabled=true",
      "citylens.mq.group-prefix=citylens-integration",
      "citylens.analytics.enabled=true",
      "citylens.analytics.group=citylens-order-flow-integration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RocketMqIntegrationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired BusinessOutboxMapper businessOutboxMapper;
  @Autowired TransactionTemplate transactions;
  @Autowired BusinessOutboxServiceImpl outbox;
  @Autowired OutboxRelayServiceImpl relay;
  @Autowired RocketMqTransport transport;
  @Autowired ObjectMapper json;
  @Autowired IBusinessEventService handler;
  @Autowired IBehaviorJournalService journal;
  @Autowired MeterRegistry metrics;
  @Autowired VoucherOrderServiceImpl orders;
  @Autowired SeckillServiceImpl coordinator;
  @Autowired StringRedisTemplate redis;
  private static final long SKU = 916001;
  private static final long USER = 916002;

  @BeforeEach
  void isolate() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", SKU);
    jdbc.update("DELETE FROM tb_voucher WHERE id=?", SKU);
    jdbc.update(
        "INSERT INTO "
            + "tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(?,1,'rocket-test','rules',100,200,0,1)",
        SKU);
    UserDTO user = new UserDTO();
    user.setId(USER);
    UserHolder.saveUser(user);
  }

  @AfterEach
  void clear() {
    UserHolder.removeUser();
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long until = System.currentTimeMillis() + 45000;
    while (System.currentTimeMillis() < until) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(100);
    }
    fail("真实消息链路未在 45 秒内完成");
  }

  @Test
  void brokerRedeliversVoucherListInvalidationAfterCommit() throws Exception {
    // 只测独立的店铺键。提交后重新放入旧目录，必须由真实 RocketMQ 消费者再次删除。
    long shopId = 916099L;
    String key = "cache:voucher-list:" + shopId;
    long eventId =
        transactions.execute(
            tx -> {
              outbox.appendVoucherListInvalidation(shopId);
              return jdbc.queryForObject(
                  "SELECT MAX(id) FROM tb_business_outbox WHERE kind='VOUCHER_LIST_INVALIDATE' "
                      + "AND aggregate_id=?",
                  Long.class,
                  shopId);
            });
    redis.opsForValue().set(key, "stale");
    // 仅把本次任务交给独立生产者。故障期间共享消费者和正常的发送器都保持原配置。
    // 绑定回环地址的临时端口但不监听，防止端口被其他服务复用，也不会向宿主机或外部网络发请求。
    var meters = new SimpleMeterRegistry();
    try (Socket reserved = new Socket()) {
      reserved.bind(new InetSocketAddress("127.0.0.1", 0));
      var offline = new RocketMqTransport(json, handler, meters);
      ReflectionTestUtils.setField(offline, "nameserver", "127.0.0.1:" + reserved.getLocalPort());
      ReflectionTestUtils.setField(offline, "prefix", "fault-" + UUID.randomUUID());
      ReflectionTestUtils.setField(offline, "businessTopic", "CityLensBusiness");
      ReflectionTestUtils.setField(offline, "timeout", 1500);
      ReflectionTestUtils.setField(offline, "consumerEnabled", false);
      try {
        offline.start();
        var probe = FaultProbe.start("rocketmq");
        deliverOnlyThisEvent(offline, meters, eventId);
        // 真实生产者无法取得路由。必须由投递服务记录失败并释放租约，不能误把发送异常当作成功。
        assertEquals(
            1,
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM tb_business_outbox WHERE id=? AND state='PENDING'"
                    + " AND attempts=1 AND last_error LIKE '%RocketMQ 投递结果未确认%'"
                    + " AND next_attempt_at IS NOT NULL AND lease_owner IS NULL"
                    + " AND lease_until IS NULL AND sent_at IS NULL AND consumed_at IS NULL",
                Integer.class, eventId));
        assertEquals("stale", redis.opsForValue().get(key));
        assertEquals(0, cacheReceipts(eventId));
        probe.detected();

        // 使用应用原来的发送器走真实 Broker。等待生产代码的退避时间到期，不手工改状态或重建事件。
        await(
            () -> {
              relay.relayOutboxBatch();
              return "DONE".equals(businessOutboxMapper.selectEventById(eventId).getState());
            });
        assertEquals(false, redis.hasKey(key));
        assertEquals(1, cacheReceipts(eventId));
        assertEquals(
            1,
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM tb_business_outbox WHERE id=? AND attempts=1"
                    + " AND consumed_at IS NOT NULL AND last_error IS NULL",
                Integer.class,
                eventId));
        probe.restored(1);
      } finally {
        offline.stop();
      }
    } finally {
      // SimpleMeterRegistry 提供 close 方法，但未实现 AutoCloseable，显式释放测试指标。
      meters.close();
    }
  }

  private void deliverOnlyThisEvent(
      RocketMqTransport offline, SimpleMeterRegistry meters, long eventId) {
    // 专用投递器复用原来的领取、续租、失败回写逻辑，只更换它自己的发布器。按事件号限定故障范围，
    // 避免把隔离测试库中其他订单的待发任务一起交给不可用地址。领取事务提交后才执行网络调用。
    var providers = new DefaultListableBeanFactory();
    providers.registerSingleton("offline", offline);
    var failedRelay =
        new OutboxRelayServiceImpl(
            transactions, providers.getBeanProvider(EventPublisher.class), handler, meters);
    ReflectionTestUtils.setField(failedRelay, "businessOutboxMapper", businessOutboxMapper);
    ReflectionTestUtils.setField(failedRelay, "mqEnabled", true);
    String owner = UUID.randomUUID().toString();
    var task =
        transactions.execute(
            tx -> {
              var row = businessOutboxMapper.selectEventForUpdate(eventId);
              assertEquals("PENDING", row.getState());
              assertEquals(1, businessOutboxMapper.claimEvent(owner, 60, eventId));
              return row;
            });
    ReflectionTestUtils.invokeMethod(failedRelay, "sendClaimedTask", task, owner);
  }

  private int cacheReceipts(long eventId) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM tb_message_inbox WHERE event_id=? AND consumer_group='cache'",
        Integer.class,
        eventId);
  }

  private double duplicates(String group) {
    return metrics
        .counter("citylens.mq.consumptions", "group", group, "result", "duplicate")
        .count();
  }

  @Test
  void realBrokerAcceptsAndDeduplicatesRepeatedDelivery() throws Exception {
    transactions.execute(
        tx -> {
          outbox.appendBusinessEvent("ORDER_CREATED", 916003, USER);
          return null;
        });
    long id =
        jdbc.queryForObject(
            "SELECT MAX(id) FROM tb_business_outbox WHERE kind='ORDER_CREATED' AND aggregate_id=?",
            Long.class,
            916003L);
    double before = duplicates("orders");
    BusinessEvent event = BusinessEvent.from(businessOutboxMapper.selectEventById(id));
    for (int i = 0; i < 5; i++) {
      transport.publish(event);
    }
    // 第一次落库后还必须等到另外四次消费进入去重分支，再核对业务结果。
    await(() -> duplicates("orders") >= before + 4);
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_message_inbox WHERE event_id=? AND "
                + "consumer_group='orders'",
            Long.class,
            id));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_order_event_history WHERE event_id=?", Long.class, id));
    assertEquals(
        "DONE",
        jdbc.queryForObject("SELECT state FROM tb_business_outbox WHERE id=?", String.class, id));
  }

  @Test
  void orderAndPaymentTravelThroughRocketMqThenKafka() throws Exception {
    // 同一订单经过两个真实 Broker。只触发应用的投递批次，不在测试代码中直接调用消费者。
    long order = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
    assertTrue(orders.payMockOrder(order, 100L).getSuccess());
    String business =
        " FROM tb_business_outbox b JOIN tb_message_inbox i"
            + " ON i.event_id=b.id AND i.consumer_group='orders'"
            + " JOIN tb_behavior_outbox a ON a.event_id=CONCAT('order:',b.id)";
    String scope =
        " WHERE b.aggregate_id=? AND b.kind IN ('ORDER_CREATED','ORDER_PAID')"
            + " AND b.state='DONE' AND b.consumed_at IS NOT NULL";
    await(
        () -> {
          relay.relayOutboxBatch();
          return jdbc.queryForObject(
                  "SELECT COUNT(DISTINCT b.kind)" + business + scope, Integer.class, order)
              == 2;
        });

    String delivered =
        "SELECT e.action"
            + business
            + " JOIN tb_behavior_event e ON e.event_id=a.event_id"
            + scope
            + " AND a.state='SENT' AND a.sent_at IS NOT NULL"
            + " AND e.object_id=b.aggregate_id AND e.user_id=? AND e.shop_id=1"
            + " AND e.source='ORDINARY' AND e.schema_version=2"
            + " AND e.action=IF(b.kind='ORDER_CREATED','ORDER','PAID') ORDER BY e.action";
    await(
        () -> {
          journal.relayAnalyticsOutboxBatch();
          return jdbc.queryForList(delivered, String.class, order, USER).size() == 2;
        });
    assertEquals(List.of("ORDER", "PAID"), jdbc.queryForList(delivered, String.class, order, USER));
  }

  @Test
  void realTimerClosesUnpaidOrderAndPreservesPaidOrder() throws Exception {
    long unpaid = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
    long deadline =
        jdbc.queryForObject(
            "SELECT id FROM tb_business_outbox WHERE aggregate_id=? AND kind='ORDER_EXPIRE'",
            Long.class,
            unpaid);
    jdbc.update(
        "UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(SECOND,4,NOW(3)) WHERE id=?", unpaid);
    jdbc.update(
        "UPDATE tb_business_outbox SET deliver_at=(SELECT expire_at FROM "
            + "tb_voucher_order WHERE id=?) WHERE id=?",
        unpaid,
        deadline);
    relay.relayOutboxBatch();
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, unpaid));
    await(
        () ->
            jdbc.queryForObject(
                    "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, unpaid)
                == 4);
    long paid = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
    assertNotEquals(unpaid, paid);
    long paidDeadline =
        jdbc.queryForObject(
            "SELECT id FROM tb_business_outbox WHERE aggregate_id=? AND kind='ORDER_EXPIRE'",
            Long.class,
            paid);
    jdbc.update(
        "UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(SECOND,4,NOW(3)) WHERE id=?", paid);
    jdbc.update(
        "UPDATE tb_business_outbox SET deliver_at=(SELECT expire_at FROM "
            + "tb_voucher_order WHERE id=?) WHERE id=?",
        paid,
        paidDeadline);
    assertTrue(orders.payMockOrder(paid, 100L).getSuccess());
    relay.relayOutboxBatch();
    await(
        () ->
            "DONE"
                .equals(
                    jdbc.queryForObject(
                        "SELECT state FROM tb_business_outbox WHERE id=?",
                        String.class,
                        paidDeadline)));
    assertEquals(
        2,
        jdbc.queryForObject("SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, paid));
  }

  @Test
  void luaStreamHandoffAndRocketFulfillmentRemainIdempotent() throws Exception {
    long sku = 916010;
    jdbc.update("DELETE FROM tb_seckill_reservation WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_seckill_activity WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_voucher WHERE id=?", sku);
    jdbc.update(
        "INSERT INTO "
            + "tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(?,1,'mq-seckill','rules',0,100,1,1)",
        sku);
    jdbc.update(
        "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
            + "VALUES(?,1,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(DAY,1,NOW()))",
        sku);
    jdbc.update("INSERT INTO tb_seckill_activity(voucher_id,total_stock) VALUES(?,1)", sku);
    redis.delete(
        Arrays.asList(
            "seckill:stock:" + sku,
            "seckill:order:" + sku,
            "seckill:requests:" + sku,
            "seckill:activity:" + sku));
    assertTrue(coordinator.publishActivity(sku).getSuccess());
    long order = ((Number) orders.seckillVoucher(sku).getData()).longValue();
    List<MapRecord<String, Object, Object>> records =
        redis
            .opsForStream()
            .read(
                Consumer.from("g1", "mq-test"),
                StreamReadOptions.empty().count(100),
                StreamOffset.create("stream.orders", ReadOffset.lastConsumed()));
    MapRecord<String, Object, Object> record =
        records.stream()
            .filter(r -> String.valueOf(order).equals(String.valueOf(r.getValue().get("id"))))
            .findFirst()
            .orElseThrow(AssertionError::new);
    ReflectionTestUtils.invokeMethod(coordinator, "handleOrderStreamMessage", record);
    ReflectionTestUtils.invokeMethod(coordinator, "handleOrderStreamMessage", record);
    assertEquals("PROCESSING", coordinator.queryReservationState(order));
    assertEquals(
        0L,
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE id=?", Long.class, order));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_business_outbox WHERE idempotency_key=?",
            Long.class,
            "seckill:" + order));
    relay.relayOutboxBatch();
    await(() -> "SUCCESS".equals(coordinator.queryReservationState(order)));
    long event =
        jdbc.queryForObject(
            "SELECT id FROM tb_business_outbox WHERE idempotency_key=?",
            Long.class,
            "seckill:" + order);
    double before = duplicates("fulfillment");
    transport.publish(BusinessEvent.from(businessOutboxMapper.selectEventById(event)));
    await(() -> duplicates("fulfillment") >= before + 1);
    assertEquals(
        1L,
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE id=?", Long.class, order));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, sku));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + sku));
  }
}
