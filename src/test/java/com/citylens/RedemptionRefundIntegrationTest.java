package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.dto.Result;
import com.citylens.service.IOrderRefundService;
import com.citylens.service.IVoucherRedemptionService;
import java.util.ArrayList;
import java.util.List;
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

/** 模拟支付渠道只承担退款应答，真实订单、核销凭证、退款单及状态流水都保存在隔离库。 */
@SpringBootTest(
    properties = {
      "citylens.payment.mock-enabled=true",
      "citylens.payment.sandbox-enabled=false",
      "citylens.reliability.scheduling-enabled=false"
    })
class RedemptionRefundIntegrationTest {
  private static final long OWNER = 37001;
  private static final long SHOP = 1;
  @Autowired private IVoucherRedemptionService redemption;
  @Autowired private IOrderRefundService refunds;
  @Autowired private JdbcTemplate jdbc;
  private Long id;
  private long operator;

  @BeforeEach
  void preparePaidOrder() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    long order = ThreadLocalRandom.current().nextLong(7_000_000_000_000_000_000L, Long.MAX_VALUE);
    jdbc.update(
        "INSERT INTO tb_voucher_order(id,user_id,voucher_id,shop_id_snapshot,"
            + "status,pay_time,pay_value_snapshot,voucher_type_snapshot)"
            + " VALUES(?,?,1,?,2,NOW(),1200,0)",
        order,
        OWNER,
        SHOP);
    id = order;
    jdbc.update(
        "INSERT INTO tb_channel_payment"
            + "(order_id,channel,payment_no,amount_cents,channel_trade_no,state)"
            + " VALUES(?,'MOCK',?,1200,?,'PAID')",
        id,
        "M" + id,
        "test-M" + id);
    // 同一操作员在两家店均有权限，跨店失败才能说明服务校验了订单的适用店铺。
    // 随机操作员仅用于此订单，清理时不会移除其他测试或原有商家的权限。
    long clerk = ThreadLocalRandom.current().nextLong(1_000_000_000L, 2_000_000_000L);
    jdbc.update(
        "INSERT INTO tb_shop_operator(shop_id,user_id) VALUES(?,?),(?,?)",
        SHOP,
        clerk,
        SHOP + 1,
        clerk);
    operator = clerk;
  }

  @AfterEach
  void cleanOwnData() {
    // 竞争线程各自提交数据库事务，按成功创建的订单和店员清理，无需清空整张表。
    if (operator != 0) {
      jdbc.update(
          "DELETE FROM tb_shop_operator WHERE user_id=? AND shop_id IN (?,?)",
          operator,
          SHOP,
          SHOP + 1);
    }
    if (id != null) {
      jdbc.update("DELETE FROM tb_business_outbox WHERE aggregate_id=?", id);
      jdbc.update("DELETE FROM tb_order_transition WHERE order_id=?", id);
      // 每个测试用新订单编号，按订单清理退款提醒。
      jdbc.update("DELETE FROM tb_inbox WHERE kind='REFUND' AND target_id=?", id);
      jdbc.update("DELETE FROM tb_order_refund WHERE order_id=?", id);
      jdbc.update("DELETE FROM tb_voucher_redemption WHERE order_id=?", id);
      jdbc.update("DELETE FROM tb_channel_payment WHERE order_id=?", id);
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=?", id);
    }
  }

  @Test
  void onlyOneOperatorRequestCanConsumeTheSameToken() throws Exception {
    // 同一凭证同时提交八次。即使请求在数据库行锁处排队，也只能有一个请求核销成功。
    String token = issue();
    CyclicBarrier gate = new CyclicBarrier(8);
    List<Future<Boolean>> attempts = new ArrayList<>();
    try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 8; i++) {
        attempts.add(
            workers.submit(
                () -> {
                  gate.await(5, TimeUnit.SECONDS);
                  return redemption.redeem(SHOP, operator, token).getSuccess();
                }));
      }
      int successes = 0;
      for (Future<Boolean> attempt : attempts) {
        if (attempt.get(10, TimeUnit.SECONDS)) {
          successes++;
        }
      }
      assertEquals(1, successes);
    }
    assertFalse(refunds.refund(id, OWNER).getSuccess());
    assertRedeemed();
  }

  @Test
  void ownershipAndShopChecksProtectTheOriginalCredential() {
    // 拒绝其他用户领码、退款、未授权店员及有权限的错误店铺。错误请求不能消耗有效凭证。
    assertFalse(redemption.issue(id, OWNER + 1).getSuccess());
    assertFalse(refunds.refund(id, OWNER + 1).getSuccess());
    String token = issue();
    assertFalse(redemption.redeem(SHOP, OWNER, token).getSuccess());
    assertFalse(redemption.redeem(SHOP + 1, operator, token).getSuccess());
    assertTrue(redemption.redeem(SHOP, operator, token).getSuccess());
    assertRedeemed();
  }

  @Test
  void expiredAndReplacedTokensCannotConsumeTheVoucher() {
    String replaced = issue();
    String current = issue();
    assertFalse(redemption.redeem(SHOP, operator, replaced).getSuccess());
    // 使用数据库时钟制造到期边界，不让测试真实等待两分钟。凭证过期不意味着订单已核销。
    jdbc.update("UPDATE tb_voucher_redemption SET expires_at=NOW(3) WHERE order_id=?", id);
    assertFalse(redemption.redeem(SHOP, operator, current).getSuccess());
    assertEquals(1, count("SELECT COUNT(*) FROM tb_voucher_order WHERE id=? AND status=2"));
    assertEquals(0, count("SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?"));
    assertTrue(redemption.redeem(SHOP, operator, issue()).getSuccess());
    assertRedeemed();
  }

  @Test
  void repeatedRefundsKeepOneRefundAndInvalidateTheToken() {
    String token = issue();
    assertTrue(refunds.refund(id, OWNER).getSuccess());
    String original = refundNumber();
    assertNotNull(original);
    assertFalse(original.isBlank());
    // 同一订单重复提交时，不能创建新的退款单或重复走一次退款状态转换。
    Result<?> replay = refunds.refund(id, OWNER);
    assertTrue(replay.getSuccess());
    assertEquals(original, replay.getData());
    assertEquals(original, refundNumber());
    assertFalse(redemption.redeem(SHOP, operator, token).getSuccess());
    assertFalse(redemption.issue(id, OWNER).getSuccess());
    assertRefunded();
  }

  @Test
  void redemptionAndRefundCannotBothSucceed() throws Exception {
    String token = issue();
    CyclicBarrier gate = new CyclicBarrier(2);
    try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<Boolean> use =
          workers.submit(
              () -> {
                gate.await(5, TimeUnit.SECONDS);
                return redemption.redeem(SHOP, operator, token).getSuccess();
              });
      Future<Boolean> refund =
          workers.submit(
              () -> {
                gate.await(5, TimeUnit.SECONDS);
                return refunds.refund(id, OWNER).getSuccess();
              });
      // 不限定哪个事务先获得锁。既要排除重复给付，也要防止两个请求都失败却无人处理。
      boolean used = use.get(10, TimeUnit.SECONDS);
      assertNotEquals(used, refund.get(10, TimeUnit.SECONDS));
      if (used) {
        assertRedeemed();
      } else {
        assertRefunded();
      }
    }
  }

  private String issue() {
    // 原始凭证只在测试进程中使用，不写入日志或断言提示。
    Result<String> issued = redemption.issue(id, OWNER);
    assertTrue(issued.getSuccess());
    assertNotNull(issued.getData());
    assertFalse(issued.getData().isBlank());
    return issued.getData();
  }

  private String refundNumber() {
    return jdbc.queryForObject(
        "SELECT refund_no FROM tb_order_refund WHERE order_id=?", String.class, id);
  }

  private void assertRedeemed() {
    // 成功核销留下操作人和核销时间，不能同时存在退款成功流水。
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM tb_voucher_order"
                + " WHERE id=? AND status=3 AND use_time IS NOT NULL AND refund_time IS NULL"));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_redemption"
                + " WHERE order_id=? AND shop_id=? AND operator_id=? AND redeemed_at IS NOT NULL",
            Integer.class,
            id,
            SHOP,
            operator));
    assertEquals(0, count("SELECT COUNT(*) FROM tb_order_refund WHERE order_id=?"));
    assertEquals(1, count("SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?"));
  }

  private void assertRefunded() {
    // 首次退款与重复提交共享同一退款号，实际入口也只能发出一封退款到账提醒。
    assertEquals(1, count("SELECT COUNT(*) FROM tb_inbox WHERE target_id=? AND kind='REFUND'"));
    // 从已支付到退款中、再到已退款，付款订单只允许出现两条转换和一笔成功退款。
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM tb_voucher_order"
                + " WHERE id=? AND status=6 AND refund_time IS NOT NULL AND use_time IS NULL"));
    assertEquals(
        1, count("SELECT COUNT(*) FROM tb_order_refund WHERE order_id=? AND state='SUCCESS'"));
    assertEquals(1, count("SELECT COUNT(*) FROM tb_order_refund WHERE order_id=?"));
    assertEquals(2, count("SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?"));
    assertEquals(
        0,
        count(
            "SELECT COUNT(*) FROM tb_voucher_redemption"
                + " WHERE order_id=? AND redeemed_at IS NOT NULL"));
  }

  private int count(String sql) {
    return jdbc.queryForObject(sql, Integer.class, id);
  }
}
