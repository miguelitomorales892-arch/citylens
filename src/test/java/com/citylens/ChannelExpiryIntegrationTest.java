package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citylens.payment.SandboxClient;
import com.citylens.payment.SandboxClient.Trade;
import com.citylens.service.IOrderLifecycleService;
import com.citylens.service.IPaymentPostingService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 只替换外部支付网关，订单加锁、支付确认、条件关单及事件登记都经过 MySQL。 */
@SpringBootTest(
    properties = {
      "citylens.payment.sandbox-enabled=true",
      "citylens.payment.alipay.app-id=2000010100000001",
      "citylens.payment.alipay.seller-id=1000000000000001",
      "citylens.reliability.scheduling-enabled=false"
    })
class ChannelExpiryIntegrationTest {
  @Autowired private IOrderLifecycleService lifecycle;
  @Autowired private IPaymentPostingService posting;
  @Autowired private JdbcTemplate jdbc;
  @MockitoBean private SandboxClient client;
  private Long id;
  private String number;
  private String trade;

  @BeforeEach
  void createExpiredOrder() {
    // 使用数据库时钟设置截止时间，无需等待整段支付倒计时。只在指定隔离库写测试订单。
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    long candidate =
        ThreadLocalRandom.current().nextLong(7_000_000_000_000_000_000L, Long.MAX_VALUE);
    jdbc.update(
        "INSERT INTO tb_voucher_order"
            + "(id,user_id,voucher_id,status,pay_value_snapshot,voucher_type_snapshot,expire_at)"
            + " VALUES(?,36001,960001,1,1200,0,TIMESTAMPADD(MINUTE,-1,NOW()))",
        candidate);
    id = candidate;
    number = "A" + id;
    trade = "20000101" + id;
  }

  private void startPayment() {
    // 本地已有支付单表示用户打开过收银台，订单仍待支付不能证明渠道尚未扣款。
    jdbc.update(
        "INSERT INTO tb_channel_payment(order_id,channel,payment_no,amount_cents,state)"
            + " VALUES(?,'ALIPAY',?,1200,'PENDING')",
        id,
        number);
  }

  @AfterEach
  void cleanOwnData() {
    // 并发提交产生的事件和流水来自独立事务，按本测试成功插入的唯一订单号清理。
    if (id != null) {
      jdbc.update("DELETE FROM tb_business_outbox WHERE aggregate_id=?", id);
      jdbc.update("DELETE FROM tb_order_transition WHERE order_id=?", id);
      jdbc.update("DELETE FROM tb_channel_payment WHERE order_id=?", id);
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=?", id);
    }
  }

  @Test
  void repeatedExpiryWithoutPaymentClosesOnlyOnce() {
    assertTrue(lifecycle.closeExpiredOrdinaryOrder(id));
    assertFalse(lifecycle.closeExpiredOrdinaryOrder(id));
    assertOrder(4, 1, 0);
    verifyNoInteractions(client);
  }

  @Test
  void aPaidPriceSeckillOrderAlsoExpiresOnlyOnce() {
    // 付费秒杀券与普通券共用支付期限，只有关单成功后才有库存返还依据。
    // 这里保留待支付状态，将订单类型快照改为秒杀，验证重复关单不会多登记一次关闭事件。
    jdbc.update("UPDATE tb_voucher_order SET voucher_type_snapshot=1 WHERE id=?", id);
    startPayment();
    when(client.query(number)).thenReturn(new Trade(number, trade, 1200, "WAIT_BUYER_PAY"));
    when(client.close(number)).thenReturn(true);
    assertTrue(lifecycle.closeExpiredOrdinaryOrder(id));
    assertFalse(lifecycle.closeExpiredOrdinaryOrder(id));
    assertOrder(4, 1, 0);
    verify(client).close(number);
  }

  @Test
  void timeoutKeepsTheOrderAvailableForReconciliation() {
    // 查单超时只意味着结果未知，既不能直接发券，也不能根据本地到期时间推断未扣款。
    startPayment();
    when(client.query(number)).thenThrow(new IllegalStateException("模拟渠道查询超时"));
    assertFalse(lifecycle.closeExpiredOrdinaryOrder(id));
    verify(client).query(number);
    verify(client, never()).close(number);
    assertOrder(1, 0, 0);
  }

  @Test
  void waitingForPaymentIsNotEnoughWithoutGatewayClosure() {
    startPayment();
    when(client.query(number)).thenReturn(new Trade(number, trade, 1200, "WAIT_BUYER_PAY"));
    when(client.close(number)).thenReturn(false);
    assertFalse(lifecycle.closeExpiredOrdinaryOrder(id));
    verify(client).close(number);
    assertOrder(1, 0, 0);
  }

  @Test
  void confirmedClosureAndLatePaymentsDoNotIssueVouchers() {
    startPayment();
    when(client.query(number)).thenReturn(new Trade(number, trade, 1200, "WAIT_BUYER_PAY"));
    when(client.close(number)).thenReturn(true);
    assertTrue(lifecycle.closeExpiredOrdinaryOrder(id));
    verify(client).close(number);
    assertOrder(4, 1, 0);
    // 已关闭后出现可信扣款通知，保留差异供后续对账。重放时不能把已取消的订单改成已支付。
    for (int attempt = 0; attempt < 2; attempt++) {
      assertFalse(posting.settle(id, "ALIPAY", number, trade, 1200).getSuccess());
      assertReview();
      assertOrder(4, 1, 0);
    }
  }

  @Test
  void paidAtGatewayButExpiredLocallyNeedsReview() {
    // 缺失支付回调时，关单前的主动查单发现渠道已付款，必须保留渠道流水以便追查。
    startPayment();
    when(client.query(number)).thenReturn(new Trade(number, trade, 1200, "TRADE_SUCCESS"));
    assertFalse(lifecycle.closeExpiredOrdinaryOrder(id));
    verify(client, never()).close(number);
    assertOrder(1, 0, 0);
    assertReview();
  }

  @Test
  void earlyExpiryMessageCannotCancelAnOnTimePayment() {
    // 延迟消息提前到达时先验证还在倒计时内。按时付款后再模拟消息重新投递。
    jdbc.update(
        "UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(MINUTE,5,NOW()) WHERE id=?", id);
    startPayment();
    assertFalse(lifecycle.closeExpiredOrdinaryOrder(id));
    assertOrder(1, 0, 0);
    assertTrue(posting.settle(id, "ALIPAY", number, trade, 1200).getSuccess());
    jdbc.update(
        "UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(MINUTE,-1,NOW()) WHERE id=?", id);
    assertFalse(lifecycle.closeExpiredOrdinaryOrder(id));
    assertOrder(2, 0, 1);
  }

  @Test
  void staleUnpaidQueryCannotOverwriteConcurrentPaymentReview() throws Exception {
    // 用两个门闩精确控制顺序。查单请求已发出，返回值暂时滞留，此时让真实入账事务提交。
    // 如果网络调用仍持有订单行锁，第二个事务无法及时完成；若不重新锁行核对，旧结果会误关单。
    startPayment();
    CountDownLatch asked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(client.query(number))
        .thenAnswer(
            invocation -> {
              asked.countDown();
              assertTrue(release.await(15, TimeUnit.SECONDS));
              return new Trade(number, trade, 1200, "WAIT_BUYER_PAY");
            });
    when(client.close(number)).thenReturn(true);
    try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<Boolean> close = workers.submit(() -> lifecycle.closeExpiredOrdinaryOrder(id));
      try {
        assertTrue(asked.await(5, TimeUnit.SECONDS));
        Future<Boolean> paid =
            workers.submit(() -> posting.settle(id, "ALIPAY", number, trade, 1200).getSuccess());
        assertFalse(paid.get(5, TimeUnit.SECONDS));
        assertReview();
      } finally {
        release.countDown();
      }
      assertFalse(close.get(5, TimeUnit.SECONDS));
    }
    assertReview();
    assertOrder(1, 0, 0);
  }

  private void assertReview() {
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_channel_payment"
                + " WHERE order_id=? AND state='REVIEW' AND channel_trade_no=?",
            Integer.class,
            id,
            trade));
  }

  private void assertOrder(int status, int closed, int paid) {
    // 截止提醒可重新登记，付款和关单事件则必须互斥，状态转换流水也只能记录一次。
    assertEquals(
        status,
        jdbc.queryForObject("SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, id));
    assertEquals(closed, events("ORDER_CLOSED"));
    assertEquals(paid, events("ORDER_PAID"));
    assertEquals(
        closed + paid,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?", Integer.class, id));
  }

  private int events(String kind) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM tb_business_outbox WHERE aggregate_id=? AND kind=?",
        Integer.class,
        id,
        kind);
  }
}
