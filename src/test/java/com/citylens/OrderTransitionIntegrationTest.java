package com.citylens;

import static com.citylens.enums.OrderStatus.CANCELLED;
import static com.citylens.enums.OrderStatus.PAID;
import static com.citylens.enums.OrderStatus.REFUNDED;
import static com.citylens.enums.OrderStatus.REFUNDING;
import static com.citylens.enums.OrderStatus.UNPAID;
import static com.citylens.enums.OrderStatus.USED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.enums.OrderStatus;
import com.citylens.service.IOrderTransitionService;
import java.util.concurrent.CyclicBarrier;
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
import org.springframework.transaction.support.TransactionTemplate;

/** 使用真实订单行和事务验证状态机，独立读取数据库，避免仅凭方法返回值判断成功。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
class OrderTransitionIntegrationTest {
  @Autowired private IOrderTransitionService transitions;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private TransactionTemplate transactions;
  private Long orderId;

  @BeforeEach
  void createIsolatedOrder() {
    // 先核实数据库，再创建一张待支付的普通券订单。使用独立的正数大单号以避开业务样本，
    // 只有插入成功才登记清理目标，防止准备失败时误删同号的既有订单。
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    long id = ThreadLocalRandom.current().nextLong(7_000_000_000_000_000_000L, Long.MAX_VALUE);
    jdbc.update(
        "INSERT INTO tb_voucher_order"
            + "(id,user_id,voucher_id,status,pay_value_snapshot,voucher_type_snapshot)"
            + " VALUES(?,33001,930001,1,100,0)",
        id);
    orderId = id;
  }

  @AfterEach
  void removeOnlyThisOrder() {
    // 并发测试的线程各自提交事务，不能靠测试主线程的回滚清理其他线程已提交的数据。
    if (orderId != null) {
      jdbc.update("DELETE FROM tb_order_transition WHERE order_id=?", orderId);
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=?", orderId);
    }
  }

  @Test
  void paymentAndUseAreRecordedOnlyOnce() {
    assertMove(UNPAID, PAID, "支付成功", "pay");
    assertFalse(move(UNPAID, PAID, "支付成功", "pay"));
    // 关单路径本身合法，但支付已经先提交。迟到的关单请求必须返回未变更，不能覆盖付款。
    assertFalse(move(UNPAID, CANCELLED, "超时关闭", "close"));
    assertMove(PAID, USED, "商家核销", "use");
    assertFalse(move(PAID, USED, "商家核销", "use"));
    assertSnapshot(USED, 2);
    // 只暴露本人的流水，猜到订单号也不能取到另一人的操作记录。
    assertEquals(2, ((java.util.List<?>) transitions.history(orderId, 33001).getData()).size());
    assertTrue(((java.util.List<?>) transitions.history(orderId, 33002).getData()).isEmpty());
  }

  @Test
  void illegalTransitionsLeaveNoHistoryAndCancellationIsFinal() {
    // 区分状态图不允许的跳转和并发导致的旧状态不匹配，便于调用方识别错误的业务流程。
    assertThrows(IllegalArgumentException.class, () -> move(UNPAID, USED, "未支付核销", "bad"));
    assertSnapshot(UNPAID, 0);
    assertMove(UNPAID, CANCELLED, "超时关闭", "close");
    assertThrows(IllegalArgumentException.class, () -> move(CANCELLED, PAID, "迟到付款", "late"));
    assertSnapshot(CANCELLED, 1);
  }

  @Test
  void aFailedRefundAllowsANewRequestButNotAnOldReplay() {
    assertMove(UNPAID, PAID, "支付成功", "pay");
    assertMove(PAID, REFUNDING, "申请退款", "refund-a");
    assertMove(REFUNDING, PAID, "退款失败", "reject-a");
    // 退款失败后订单再次处于已支付状态。只做 WHERE status=2 会让旧申请再次生效，
    // 所以要用原业务单号重放，再换一个新单号发起下一次真实申请。
    assertFalse(move(PAID, REFUNDING, "申请退款", "refund-a"));
    assertSnapshot(PAID, 3);
    assertMove(PAID, REFUNDING, "申请退款", "refund-b");
    assertMove(REFUNDING, REFUNDED, "退款到账", "finish-b");
    assertSnapshot(REFUNDED, 5);
  }

  @Test
  void concurrentPaymentAndClosureCommitExactlyOneTransition() throws Exception {
    // 在两个独立线程争抢同一行，双方都从待支付出发。屏障只控制起跑时机，不假设谁先拿锁。
    CyclicBarrier gate = new CyclicBarrier(2);
    try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<Boolean> payment =
          workers.submit(
              () -> {
                gate.await(5, TimeUnit.SECONDS);
                return move(UNPAID, PAID, "支付成功", "pay");
              });
      Future<Boolean> closure =
          workers.submit(
              () -> {
                gate.await(5, TimeUnit.SECONDS);
                return move(UNPAID, CANCELLED, "超时关闭", "close");
              });
      boolean paid = payment.get(10, TimeUnit.SECONDS);
      assertNotEquals(paid, closure.get(10, TimeUnit.SECONDS));
      assertSnapshot(paid ? PAID : CANCELLED, 1);
      assertTrace(UNPAID, paid ? PAID : CANCELLED, paid ? "支付成功" : "超时关闭", paid ? "pay" : "close");
    }
  }

  @Test
  void outerRollbackRestoresOrderAndReleasesTheReference() {
    // 模拟后续业务失败。先在同一事务内确认两张表都已更新，再强制回滚并从事务外重新查询。
    // 订单、变更记录和业务单号的占用必须一起撤销，真实重试才能继续使用原支付单号。
    transactions.executeWithoutResult(
        status -> {
          assertMove(UNPAID, PAID, "支付成功", "pay");
          assertSnapshot(PAID, 1);
          status.setRollbackOnly();
        });
    assertSnapshot(UNPAID, 0);
    assertMove(UNPAID, PAID, "支付成功", "pay");
    assertSnapshot(PAID, 1);
  }

  private boolean move(OrderStatus from, OrderStatus to, String reason, String operation) {
    return transitions.move(orderId, from, to, reason, orderId + "-" + operation);
  }

  private void assertMove(OrderStatus from, OrderStatus to, String reason, String operation) {
    assertTrue(move(from, to, reason, operation));
    assertTrace(from, to, reason, operation);
  }

  private void assertTrace(OrderStatus from, OrderStatus to, String reason, String operation) {
    // 逐次核对旧状态、新状态、原因、业务单号和时间，保证按订单号可以还原完整轨迹。
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_order_transition WHERE order_id=? AND from_status=?"
                + " AND to_status=? AND reason=? AND business_ref=? AND occurred_at IS NOT NULL",
            Integer.class,
            orderId,
            from.getCode(),
            to.getCode(),
            reason,
            orderId + "-" + operation));
  }

  private void assertSnapshot(OrderStatus expected, int traceCount) {
    assertEquals(
        expected.getCode(),
        jdbc.queryForObject(
            "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, orderId));
    assertEquals(
        traceCount,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?", Integer.class, orderId));
  }
}
