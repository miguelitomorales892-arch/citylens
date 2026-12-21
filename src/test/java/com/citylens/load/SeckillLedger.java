package com.citylens.load;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 在独立压测库中，按 HTTP 返回的用户和订单核对免费秒杀券。调用方先等待异步消费者追平。 */
final class SeckillLedger {
  private final JdbcTemplate jdbc;
  private final StringRedisTemplate redis;

  SeckillLedger(JdbcTemplate jdbc, StringRedisTemplate redis) {
    this.jdbc = jdbc;
    this.redis = redis;
  }

  void verify(long sku, int stock, Map<Long, Long> accepted) throws Exception {
    assertTrue(accepted.size() <= stock, "受理用户数超过初始库存");
    assertEquals(accepted.size(), new HashSet<>(accepted.values()).size(), "不同用户共用订单号");
    int left = stock - accepted.size();
    assertEquals(
        left,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, sku),
        "MySQL 余量");
    assertEquals(String.valueOf(left), redis.opsForValue().get("seckill:stock:" + sku), "Redis 余量");
    Map<String, String> requests = new HashMap<>();
    accepted.forEach((user, order) -> requests.put(user.toString(), order.toString()));
    assertEquals(requests.keySet(), redis.opsForSet().members("seckill:order:" + sku), "购买资格");
    assertEquals(requests, redis.opsForHash().entries("seckill:requests:" + sku), "用户到订单映射");

    verifyOrders(sku, accepted);
    verifyRocketMq(sku, accepted);
    verifyKafka(sku, accepted);
    assertEquals(
        0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_dead_letter", Integer.class));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_message_failure", Integer.class));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_behavior_failure", Integer.class));
  }

  private void verifyOrders(long sku, Map<Long, Long> accepted) {
    checkRows(
        sku,
        accepted,
        "履约预约",
        """
        SELECT user_id, order_id, state='SUCCESS'
        FROM tb_seckill_reservation WHERE voucher_id=?
        """);
    checkRows(
        sku,
        accepted,
        "免费券订单",
        """
        SELECT o.user_id, o.id, o.status=2 AND o.pay_value_snapshot=0
            AND o.voucher_type_snapshot=1 AND o.expire_at IS NULL
            AND o.shop_id_snapshot=v.shop_id AND v.shop_id>0
        FROM tb_voucher_order o LEFT JOIN tb_voucher v ON v.id=o.voucher_id
        WHERE o.voucher_id=?
        """);
    checkRows(
        sku,
        accepted,
        "建单流水",
        """
        SELECT o.user_id, o.id, t.from_status IS NULL AND t.to_status=2
            AND t.business_ref=CONCAT('create:',o.id)
        FROM tb_voucher_order o JOIN tb_order_transition t ON t.order_id=o.id
        WHERE o.voucher_id=?
        """);
    checkRows(
        sku,
        accepted,
        "抢券通知",
        """
        SELECT i.recipient_id, o.id, i.target_id=o.id AND i.event_key=CONCAT('created:',o.id)
        FROM tb_voucher_order o JOIN tb_inbox i ON i.source_id=o.id AND i.kind='SECKILL'
        WHERE o.voucher_id=?
        """);
  }

  private void verifyRocketMq(long sku, Map<Long, Long> accepted) {
    // 消费提交可能早于发送方回写 SENT，此时正确的 DONE 行允许没有 sent_at。
    checkRows(
        sku,
        accepted,
        "RocketMQ 履约回执",
        """
        SELECT f.user_id, o.id, f.state='DONE' AND f.consumed_at IS NOT NULL
            AND f.idempotency_key=CONCAT('seckill:',o.id) AND i.consumer_group='fulfillment'
        FROM tb_voucher_order o JOIN tb_business_outbox f ON f.aggregate_id=o.id
        LEFT JOIN tb_message_inbox i ON i.event_id=f.id
        WHERE o.voucher_id=? AND f.kind='SECKILL_FULFILL'
        """);
    // 免费券只有建单事件，出现支付、到期或关闭事件均应失败。
    checkRows(
        sku,
        accepted,
        "RocketMQ 建单回执及历史",
        """
        SELECT c.user_id, o.id, c.kind='ORDER_CREATED' AND c.state='DONE'
            AND c.consumed_at IS NOT NULL AND i.consumer_group='orders'
            AND h.order_id=o.id AND h.event_type=c.kind
        FROM tb_voucher_order o JOIN tb_business_outbox c ON c.aggregate_id=o.id
        LEFT JOIN tb_message_inbox i ON i.event_id=c.id
        LEFT JOIN tb_order_event_history h ON h.event_id=c.id
        WHERE o.voucher_id=?
          AND c.kind IN ('ORDER_CREATED','ORDER_PAID','ORDER_EXPIRE','ORDER_CLOSED')
        """);
  }

  private void verifyKafka(long sku, Map<Long, Long> accepted) {
    // CLAIM 沿用预约订单号，ORDER 沿用创建事件编号。按业务对象反查，重复统计也会被发现。
    checkRows(
        sku,
        accepted,
        "Kafka 受理事件",
        """
        SELECT e.user_id, o.id, e.source='SECKILL' AND e.shop_id=o.shop_id_snapshot
            AND e.event_id=CONCAT('CLAIM:',o.id) AND b.shop_id=e.shop_id
            AND b.state='SENT' AND b.sent_at IS NOT NULL
        FROM tb_voucher_order o JOIN tb_behavior_event e ON e.object_id=o.id
        LEFT JOIN tb_behavior_outbox b ON b.event_id=e.event_id
        WHERE o.voucher_id=? AND e.action='CLAIM'
        """);
    checkRows(
        sku,
        accepted,
        "Kafka 建单事件",
        """
        SELECT e.user_id, o.id, e.action='ORDER' AND e.source='SECKILL'
            AND e.shop_id=o.shop_id_snapshot AND e.event_id=CONCAT('order:',h.event_id)
            AND b.shop_id=e.shop_id AND b.state='SENT' AND b.sent_at IS NOT NULL
        FROM tb_voucher_order o JOIN tb_behavior_event e ON e.object_id=o.id
        LEFT JOIN tb_behavior_outbox b ON b.event_id=e.event_id
        LEFT JOIN tb_order_event_history h ON h.order_id=o.id
        WHERE o.voucher_id=? AND e.action IN ('ORDER','PAID')
        """);
  }

  // 每条查询返回用户、订单、业务约束。每个用户必须恰好出现一次，不能用重复行抵消丢失行。
  private void checkRows(long sku, Map<Long, Long> accepted, String label, String sql) {
    Set<Long> seen = new HashSet<>();
    jdbc.query(
        sql,
        row -> {
          long user = row.getLong(1);
          long order = row.getLong(2);
          assertTrue(seen.add(user), () -> label + " 重复，用户 " + user);
          assertEquals(accepted.get(user), order, () -> label + " 订单不匹配，用户 " + user);
          assertTrue(row.getBoolean(3), () -> label + " 异常，订单 " + order);
        },
        sku);
    assertEquals(accepted.size(), seen.size(), label + " 笔数");
  }
}
