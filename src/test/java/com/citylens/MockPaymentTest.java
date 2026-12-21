package com.citylens;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.conditions.update.UpdateChainWrapper;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import com.citylens.enums.OrderStatus;
import com.citylens.service.IOrderTransitionService;
import com.citylens.service.IVoucherService;
import com.citylens.service.impl.OrderLifecycleServiceImpl;
import com.citylens.service.impl.PaymentSimulationServiceImpl;
import com.citylens.service.impl.VoucherOrderServiceImpl;
import com.citylens.utils.UserHolder;
import java.io.Serializable;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class MockPaymentTest {
  static class Service extends VoucherOrderServiceImpl {
    VoucherOrder order =
        new VoucherOrder().setId(88L).setUserId(7L).setVoucherId(2001L).setStatus(1);
    UpdateChainWrapper<VoucherOrder> chain = mock(UpdateChainWrapper.class);

    @Override
    public VoucherOrder getById(Serializable id) {
      return order;
    }

    @Override
    public UpdateChainWrapper<VoucherOrder> update() {
      return chain;
    }
  }

  @Test
  void sandboxOverridesBothLocalSimulationSwitches() {
    // 同时启用两个开关时优先隔离沙箱。两条入口都应在读取订单之前拒绝，
    // 即使模拟环境的开关在容器里被意外继承，也不能绕开渠道回调直接改状态。
    Service legacy = new Service();
    ReflectionTestUtils.setField(legacy, "mockPaymentEnabled", true);
    ReflectionTestUtils.setField(legacy, "sandboxEnabled", true);
    assertFalse(legacy.payMockOrder(88L, 1200L).getSuccess());
    PaymentSimulationServiceImpl simulations = new PaymentSimulationServiceImpl(null, null);
    ReflectionTestUtils.setField(simulations, "enabled", true);
    ReflectionTestUtils.setField(simulations, "sandbox", true);
    assertFalse(simulations.run(88L, 7L, "SUCCESS").getSuccess());
  }

  @Test
  void validatesOwnerAmountStateAndIdempotence() {
    Service s = new Service();
    UserDTO user = new UserDTO();
    user.setId(7L);
    UserHolder.saveUser(user);
    IVoucherService vouchers = mock(IVoucherService.class);
    when(vouchers.getById(2001L)).thenReturn(new Voucher().setId(2001L).setPayValue(8900L));
    ReflectionTestUtils.setField(s, "voucherService", vouchers);
    TransactionTemplate tx = mock(TransactionTemplate.class);
    when(tx.execute(any()))
        .thenAnswer(
            call ->
                ((TransactionCallback<?>) call.getArgument(0))
                    .doInTransaction(mock(TransactionStatus.class)));
    ReflectionTestUtils.setField(s, "transactionTemplate", tx);
    ReflectionTestUtils.setField(s, "lifecycle", mock(OrderLifecycleServiceImpl.class));
    // 这个测试手工构造服务，显式注入流水替身，分别验证拒绝、首次支付与幂等返回。
    IOrderTransitionService transitions = mock(IOrderTransitionService.class);
    ReflectionTestUtils.setField(s, "transitions", transitions);
    try {
      assertFalse(s.payMockOrder(88L, 8900L).getSuccess());
      ReflectionTestUtils.setField(s, "mockPaymentEnabled", true);
      assertFalse(s.payMockOrder(88L, 1L).getSuccess());
      s.order.setUserId(8L);
      assertFalse(s.payMockOrder(88L, 8900L).getSuccess());
      s.order.setUserId(7L);
      s.order.setStatus(4);
      assertFalse(s.payMockOrder(88L, 8900L).getSuccess());
      verifyNoInteractions(transitions);
      s.order.setStatus(1);
      // MyBatis-Plus 的链式方法擦除泛型后可能返回 Object，当前 Mockito 的 RETURNS_SELF
      // 不会为这种方法返回包装器。按真实支付路径显式连接每一步，条件写错会让测试失败。
      when(s.chain.set("status", 2)).thenReturn(s.chain);
      when(s.chain.set(eq("pay_time"), any(LocalDateTime.class))).thenReturn(s.chain);
      when(s.chain.eq("id", 88L)).thenReturn(s.chain);
      when(s.chain.eq("user_id", 7L)).thenReturn(s.chain);
      when(s.chain.eq("status", 1)).thenReturn(s.chain);
      when(s.chain.apply("(expire_at IS NULL OR expire_at > NOW(3))")).thenReturn(s.chain);
      when(s.chain.update()).thenReturn(true);
      assertTrue(s.payMockOrder(88L, 8900L).getSuccess());
      verify(s.chain).eq("user_id", 7L);
      verify(s.chain).eq("status", 1);
      verify(transitions).record(88L, OrderStatus.UNPAID, OrderStatus.PAID, "模拟支付成功", "mock:88");
      clearInvocations(s.chain, transitions);
      s.order.setStatus(2);
      assertTrue(s.payMockOrder(88L, 8900L).getSuccess());
      verifyNoInteractions(s.chain, transitions);
    } finally {
      UserHolder.removeUser();
    }
  }
}
