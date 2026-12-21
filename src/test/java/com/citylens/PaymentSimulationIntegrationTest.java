package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.dto.UserDTO;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.service.IPaymentSimulationService;
import com.citylens.service.IVoucherOrderService;
import com.citylens.utils.UserHolder;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** 仅开启本地模拟通道，验证异常通知及恢复路径，不联系外部支付平台。 */
@SpringBootTest(
    properties = {
      "citylens.payment.mock-enabled=true",
      "citylens.reliability.scheduling-enabled=false"
    })
class PaymentSimulationIntegrationTest {
  private static final long OWNER = 34001;
  @Autowired private IPaymentSimulationService payments;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private IVoucherOrderService orders;
  @Autowired private ChannelPaymentMapper channelPayments;
  private Long orderId;

  @BeforeEach
  void prepareUnpaidOrder() {
    // 每个参数化场景也要有自己的订单。金额快照以分为单位，截止时间使用 MySQL 时钟，
    // 避免测试受到历史商品价格、机器时差或前一个场景已经支付的结果影响。
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    long id = ThreadLocalRandom.current().nextLong(7_000_000_000_000_000_000L, Long.MAX_VALUE);
    jdbc.update(
        "INSERT INTO tb_voucher_order"
            + "(id,user_id,voucher_id,status,pay_value_snapshot,voucher_type_snapshot,expire_at)"
            + " VALUES(?,?,940001,1,1200,0,TIMESTAMPADD(MINUTE,30,NOW()))",
        id,
        OWNER);
    orderId = id;
  }

  @AfterEach
  void cleanOwnData() {
    // 只有插入成功才登记清理目标。移除这一笔订单产生的异步任务及流水，
    // 防止后续消息消费测试把模拟场景留下的付款事件误认为自己的样本。
    if (orderId != null) {
      jdbc.update("DELETE FROM tb_business_outbox WHERE aggregate_id=?", orderId);
      jdbc.update("DELETE FROM tb_order_transition WHERE order_id=?", orderId);
      jdbc.update("DELETE FROM tb_channel_payment WHERE order_id=?", orderId);
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=?", orderId);
    }
  }

  @Test
  void checkoutValidatesAmountAndRecordsOneRefundablePayment() {
    UserDTO buyer = new UserDTO();
    buyer.setId(OWNER);
    UserHolder.saveUser(buyer);
    try {
      assertFalse(orders.payMockOrder(orderId, 1199L).getSuccess());
      assertEquals(0, count("SELECT COUNT(*) FROM tb_channel_payment WHERE order_id=?"));
      assertEquals(orderId.toString(), orders.payMockOrder(orderId, 1200L).getData());
      assertTrue(orders.payMockOrder(orderId, 1200L).getSuccess());
      assertCreditedOnce();
      assertMockReceipt("PAID");
      assertEquals(List.of(orderId), channelPayments.refundable(List.of(orderId), "MOCK"));
      assertTrue(channelPayments.refundable(List.of(orderId), "ALIPAY").isEmpty());
    } finally {
      UserHolder.removeUser();
    }
  }

  @Test
  void replayingTheSuccessfulNotificationTenTimesCreditsOnce() {
    // 同一笔付款先正常抵达，再重放十次。逐次检查状态及流水，重复通知不能再次发券。
    assertTrue(payments.run(orderId, OWNER, "SUCCESS").getSuccess());
    assertCreditedOnce();
    for (int replay = 0; replay < 10; replay++) {
      assertTrue(payments.run(orderId, OWNER, "SUCCESS").getSuccess());
      assertCreditedOnce();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"FAILURE", "WRONG_AMOUNT"})
  void failureOrAmountMismatchCannotCreditAnOrder(String scenario) {
    // 即便通道通知成功，只要金额和下单快照不一致也应拒绝，不能先发券再补校验。
    assertFalse(payments.run(orderId, OWNER, scenario).getSuccess());
    assertUnpaid();
  }

  @ParameterizedTest
  @CsvSource({"LOST,QUERY", "DELAY,DELIVER"})
  void missingOrDelayedNotificationCanBeRecovered(String scenario, String recovery) {
    // 每个场景从全新的待付订单开始。只有 LOST 通过查单补偿，
    // DELAY 走通知补投，保留原有回归验证但不将两条路径混记为同一次故障。
    assertUnpaid();
    assertEquals(0, count("SELECT COUNT(*) FROM tb_channel_payment WHERE order_id=?"));
    var probe = "LOST".equals(scenario) ? FaultProbe.start("payment") : null;
    assertTrue(payments.run(orderId, OWNER, scenario).getSuccess());
    // 同一笔渠道流水已经存在，本地却没有付款时间、流转或入账任务。
    // 先确认这个差异，避免把尚未发起付款的普通待付订单误判为通知丢失。
    assertMockReceipt(scenario);
    assertUnpaid();
    if (probe != null) {
      probe.detected();
    }
    assertTrue(payments.run(orderId, OWNER, recovery).getSuccess());
    assertMockReceipt("PAID");
    assertCreditedOnce();
    if (probe != null) {
      // 一笔漏通知只记一次补偿。恢复后再模拟渠道重发成功通知，核对没有重复发券。
      probe.restored(1);
      assertTrue(payments.run(orderId, OWNER, "SUCCESS").getSuccess());
      assertMockReceipt("PAID");
      assertCreditedOnce();
    }
  }

  private void assertMockReceipt(String state) {
    // 按本地模拟协议校验原支付单、渠道流水和以分为单位的金额，防止恢复时另建支付单。
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_channel_payment WHERE order_id=? AND channel='MOCK'"
                + " AND payment_no=? AND channel_trade_no=? AND amount_cents=1200 AND state=?",
            Integer.class,
            orderId,
            "M" + orderId,
            "test-M" + orderId,
            state));
  }

  @Test
  void queryTimeoutDoesNotDecideThePaymentResult() {
    // 查询超时只代表结果未知，订单仍需保留查单机会，不能据此判为失败或重复创建支付单。
    assertTrue(payments.run(orderId, OWNER, "LOST").getSuccess());
    assertFalse(payments.run(orderId, OWNER, "QUERY_TIMEOUT").getSuccess());
    assertUnpaid();
    assertTrue(payments.run(orderId, OWNER, "QUERY").getSuccess());
    assertCreditedOnce();
  }

  @Test
  void failedRefundKeepsThePaidOrder() {
    assertTrue(payments.run(orderId, OWNER, "SUCCESS").getSuccess());
    assertFalse(payments.run(orderId, OWNER, "REFUND_FAILURE").getSuccess());
    // 退款失败不能落退款成功时间，也不能让已发放的权益消失。
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM tb_voucher_order"
                + " WHERE id=? AND status=2 AND refund_time IS NULL"));
  }

  @Test
  void anotherUserCannotCreateOrConfirmThePayment() {
    // 既要保护首次发起支付，也要防止其他用户通过补投入口确认已有的支付单。
    assertFalse(payments.run(orderId, OWNER + 1, "SUCCESS").getSuccess());
    assertEquals(0, count("SELECT COUNT(*) FROM tb_channel_payment WHERE order_id=?"));
    assertTrue(payments.run(orderId, OWNER, "DELAY").getSuccess());
    assertFalse(payments.run(orderId, OWNER + 1, "DELIVER").getSuccess());
    assertUnpaid();
  }

  private void assertUnpaid() {
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE id=? AND status=1 AND pay_time IS NULL"));
    assertEquals(0, count("SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?"));
    assertEquals(0, paidEvents());
  }

  private void assertCreditedOnce() {
    // 核对实际订单、支付单、状态流水和待投递事件。只看最终状态无法识别重复产生的副作用。
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM tb_voucher_order"
                + " WHERE id=? AND status=2 AND pay_time IS NOT NULL"));
    assertEquals(1, count("SELECT COUNT(*) FROM tb_channel_payment WHERE order_id=?"));
    assertEquals(1, count("SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?"));
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM tb_order_transition"
                + " WHERE order_id=? AND from_status=1 AND to_status=2"));
    assertEquals(1, paidEvents());
  }

  private int paidEvents() {
    return count(
        "SELECT COUNT(*) FROM tb_business_outbox WHERE aggregate_id=? AND kind='ORDER_PAID'");
  }

  private int count(String sql) {
    return jdbc.queryForObject(sql, Integer.class, orderId);
  }
}
