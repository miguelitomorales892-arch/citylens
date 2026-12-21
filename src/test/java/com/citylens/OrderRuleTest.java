package com.citylens;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.citylens.enums.OrderStatus;
import com.citylens.mapper.OrderTransitionMapper;
import com.citylens.service.impl.OrderTransitionServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** 只替换数据库接口，直接执行状态迁移服务。行锁竞争和事务回滚交给集成测试验证。 */
class OrderRuleTest {
  private static final long ID = 73L;
  private static final String REASON = "测试订单迁移";
  private static final String REF = "test:73";
  private final OrderTransitionMapper changes = mock(OrderTransitionMapper.class);
  private final OrderTransitionServiceImpl rules = new OrderTransitionServiceImpl(changes);

  @ParameterizedTest
  @CsvSource({
    "UNPAID, PAID",
    "UNPAID, CANCELLED",
    "PAID, USED",
    "PAID, REFUNDING",
    "REFUNDING, REFUNDED",
    "REFUNDING, PAID"
  })
  void legalTransitionChecksIdentityBeforeWritingHistory(OrderStatus from, OrderStatus to) {
    // 退款被明确拒绝时允许恢复可用。所有合法路径都应先核对状态与业务号，再修改订单和登记流水。
    when(changes.lock(ID)).thenReturn(from.getCode());
    when(changes.advance(ID, from.getCode(), to.getCode())).thenReturn(1);
    when(changes.append(ID, from.getCode(), to.getCode(), REASON, REF)).thenReturn(1);

    assertTrue(rules.move(ID, from, to, REASON, REF));
    var calls = inOrder(changes);
    calls.verify(changes).lock(ID);
    calls.verify(changes).applied(ID, to.getCode(), REF);
    calls.verify(changes).advance(ID, from.getCode(), to.getCode());
    calls.verify(changes).append(ID, from.getCode(), to.getCode(), REASON, REF);
    calls.verifyNoMoreInteractions();
  }

  @ParameterizedTest
  @EnumSource(
      value = OrderStatus.class,
      names = {"UNPAID", "PAID"})
  void onlyTheOriginalCreatePathCanRecordAnInitialState(OrderStatus initial) {
    // 付费订单从待支付开始，免费券从已领取开始。创建事务只登记首次流水，不能借 move 凭空建单。
    assertThrows(IllegalArgumentException.class, () -> rules.move(ID, null, initial, REASON, REF));
    when(changes.append(ID, null, initial.getCode(), REASON, REF)).thenReturn(1);
    rules.record(ID, null, initial, REASON, REF);
    verify(changes).append(ID, null, initial.getCode(), REASON, REF);
    verifyNoMoreInteractions(changes);
  }

  @ParameterizedTest
  @CsvSource({
    "UNPAID, USED",
    "PAID, PAID",
    "PAID, REFUNDED",
    "REFUNDING, USED",
    "USED, REFUNDING",
    "CANCELLED, PAID",
    "REFUNDED, PAID"
  })
  void invalidTransitionsAreRejectedBeforeLocking(OrderStatus from, OrderStatus to) {
    // 非法跳转和同状态重写都不应触及数据库，尤其不能绕过退款确认环节。
    assertThrows(IllegalArgumentException.class, () -> rules.move(ID, from, to, REASON, REF));
    verifyNoInteractions(changes);
  }

  @Test
  void missingAuditFieldsCannotModifyTheOrder() {
    assertThrows(
        IllegalArgumentException.class,
        () -> rules.move(ID, OrderStatus.PAID, OrderStatus.USED, "  ", REF));
    assertThrows(
        IllegalArgumentException.class,
        () -> rules.move(ID, OrderStatus.PAID, OrderStatus.USED, REASON, null));
    verifyNoInteractions(changes);
  }

  @Test
  void concurrentRefundPreventsRedemption() {
    // 进入事务之前看到可用，真正拿锁时已在退款中。后续核销不得再写流水。
    when(changes.lock(ID)).thenReturn(OrderStatus.REFUNDING.getCode());
    assertFalse(rules.move(ID, OrderStatus.PAID, OrderStatus.USED, REASON, REF));
    verify(changes).lock(ID);
    verifyNoMoreInteractions(changes);
  }

  @Test
  void repeatedRefundReferenceIsIgnoredEvenAfterReturningToPaid() {
    // 一次失败的退款可能已恢复为 PAID。此时仅依赖前置状态会让同一份旧申请再次生效。
    when(changes.lock(ID)).thenReturn(OrderStatus.PAID.getCode());
    when(changes.applied(ID, OrderStatus.REFUNDING.getCode(), REF)).thenReturn(1);
    assertFalse(rules.move(ID, OrderStatus.PAID, OrderStatus.REFUNDING, REASON, REF));
    verify(changes).lock(ID);
    verify(changes).applied(ID, OrderStatus.REFUNDING.getCode(), REF);
    verifyNoMoreInteractions(changes);
  }

  @Test
  void failedConditionalUpdateDoesNotInventHistory() {
    when(changes.lock(ID)).thenReturn(OrderStatus.UNPAID.getCode());
    when(changes.advance(ID, 1, 2)).thenReturn(0);
    assertFalse(rules.move(ID, OrderStatus.UNPAID, OrderStatus.PAID, REASON, REF));
    verify(changes).lock(ID);
    verify(changes).applied(ID, 2, REF);
    verify(changes).advance(ID, 1, 2);
    verifyNoMoreInteractions(changes);
  }

  @Test
  void historyFailureEscapesToTheTransactionBoundary() {
    // 订单已更新而流水写入零行时，必须向事务调用方抛异常，不能返回普通失败让调用方提交。
    when(changes.lock(ID)).thenReturn(OrderStatus.UNPAID.getCode());
    when(changes.advance(ID, 1, 2)).thenReturn(1);
    when(changes.append(ID, 1, 2, REASON, REF)).thenReturn(0);
    assertThrows(
        IllegalStateException.class,
        () -> rules.move(ID, OrderStatus.UNPAID, OrderStatus.PAID, REASON, REF));
    verify(changes).append(ID, 1, 2, REASON, REF);
  }
}
