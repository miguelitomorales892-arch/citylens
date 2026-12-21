package com.citylens;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.query.QueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.UpdateChainWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.citylens.dto.UserDTO;
import com.citylens.entity.SeckillVoucher;
import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import com.citylens.service.ISeckillVoucherService;
import com.citylens.service.IVoucherService;
import com.citylens.service.impl.VoucherOrderServiceImpl;
import com.citylens.utils.UserHolder;
import java.io.Serializable;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class VoucherOrderReliabilityTest {
  static class Service extends VoucherOrderServiceImpl {
    VoucherOrder existing;
    boolean saveResult = true;

    @SuppressWarnings("unchecked")
    QueryChainWrapper<VoucherOrder> candidates = mock(QueryChainWrapper.class);

    @SuppressWarnings("unchecked")
    LambdaQueryChainWrapper<VoucherOrder> personal = mock(LambdaQueryChainWrapper.class);

    @Override
    public VoucherOrder getById(Serializable id) {
      return existing;
    }

    @Override
    public QueryChainWrapper<VoucherOrder> query() {
      return candidates;
    }

    @Override
    public LambdaQueryChainWrapper<VoucherOrder> lambdaQuery() {
      return personal;
    }

    @Override
    public boolean save(VoucherOrder order) {
      return saveResult;
    }

    void consume(VoucherOrder order) {
      createVoucherOrder(order);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void persistenceFailureRollsBackAndDuplicateDeliveryDoesNotDeductAgain() {
    Service service = new Service();
    RLock lock = mock(RLock.class);
    when(lock.tryLock()).thenReturn(true);
    RedissonClient redis = mock(RedissonClient.class);
    when(redis.getLock(anyString())).thenReturn(lock);
    ISeckillVoucherService stock = mock(ISeckillVoucherService.class);
    UpdateChainWrapper<SeckillVoucher> update = mock(UpdateChainWrapper.class);
    // 当前 Mockito 对泛型擦除成 Object 的链式方法不能依赖 RETURNS_SELF。
    // 将查重、扣库存和库存下限逐一绑定，确保触发回滚的是保存失败，而非测试替身断链。
    when(service.candidates.eq("user_id", 7L)).thenReturn(service.candidates);
    when(service.candidates.eq("voucher_id", 9L)).thenReturn(service.candidates);
    when(service.candidates.count()).thenReturn(0L);
    when(stock.update()).thenReturn(update);
    when(update.setSql("stock = stock - 1")).thenReturn(update);
    when(update.eq("voucher_id", 9L)).thenReturn(update);
    when(update.gt("stock", 0)).thenReturn(update);
    when(update.update()).thenReturn(true);
    IVoucherService vouchers = mock(IVoucherService.class);
    when(vouchers.getById(9L)).thenReturn(new Voucher().setId(9L).setPayValue(0L));
    PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    TransactionStatus status = mock(TransactionStatus.class);
    when(manager.getTransaction(any())).thenReturn(status);
    ReflectionTestUtils.setField(service, "redissonClient", redis);
    ReflectionTestUtils.setField(service, "seckillVoucherService", stock);
    ReflectionTestUtils.setField(service, "voucherService", vouchers);
    ReflectionTestUtils.setField(service, "transactionTemplate", new TransactionTemplate(manager));
    VoucherOrder order = new VoucherOrder().setId(88L).setUserId(7L).setVoucherId(9L);
    service.saveResult = false;
    assertThrows(IllegalStateException.class, () -> service.consume(order));
    verify(manager).rollback(status);
    verify(lock).unlock();
    reset(stock, manager);
    when(manager.getTransaction(any())).thenReturn(status);
    service.existing = order;
    service.consume(order);
    verifyNoInteractions(stock);
    verify(manager).commit(status);
  }

  @Test
  void lockContentionFailsConsumptionInsteadOfAcknowledgingSuccess() {
    Service service = new Service();
    RLock lock = mock(RLock.class);
    RedissonClient redis = mock(RedissonClient.class);
    when(redis.getLock(anyString())).thenReturn(lock);
    ReflectionTestUtils.setField(service, "redissonClient", redis);
    assertThrows(
        IllegalStateException.class,
        () -> service.consume(new VoucherOrder().setId(88L).setUserId(7L).setVoucherId(9L)));
    verify(lock, never()).unlock();
  }

  @Test
  @SuppressWarnings("unchecked")
  void personalReadsAlwaysUseAuthenticatedOwnerAndHeldStatus() {
    Service service = new Service();
    UserDTO user = new UserDTO();
    user.setId(7L);
    UserHolder.saveUser(user);
    // 查询包装器同样要明确返回自身。限定用户和持有状态的值，并让两次排序都到达 page。
    when(service.personal.eq(any(), eq(7L))).thenReturn(service.personal);
    when(service.personal.eq(any(), eq(2))).thenReturn(service.personal);
    when(service.personal.orderByDesc(any(SFunction.class))).thenReturn(service.personal);
    when(service.personal.page(any(Page.class))).thenReturn(new Page<VoucherOrder>(1, 20, 0));
    try {
      assertTrue(service.queryMyOrders(1, true).getSuccess());
      verify(service.personal).eq(any(), eq(7L));
      verify(service.personal).eq(any(), eq(2));
      assertFalse(service.queryMyOrders(0, false).getSuccess());
    } finally {
      UserHolder.removeUser();
    }
  }
}
