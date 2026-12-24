package com.citylens.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.citylens.dto.Result;
import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import java.util.function.Predicate;

// MyBatis-Plus 3.5.17 将 IService 移到 spring.service 包，继续复用原有的增删改查契约。
/**
 * 服务类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IVoucherOrderService extends IService<VoucherOrder> {

  /** 条件扣库存与保存订单在同一事务内完成；用户锁覆盖事务提交。 */
  void persistSeckill(VoucherOrder order);

  Result seckillVoucher(Long voucherId);

  Result orderOrdinaryVoucher(Long voucherId);

  record Placement(Long orderId, boolean created) {}

  /** 仅供已持有本人普通券锁和占位行的事务使用。当前读不符合条件时不建单。 */
  Placement placeOrdinaryInSlot(Long voucherId, Predicate<Voucher> eligible);

  Result queryMyOrder(Long orderId);

  Result queryMyVoucherOrder(Long voucherId);

  Result cancelUnpaidOrdinaryOrder(Long orderId);

  Result payMockOrder(Long orderId, Long expectedPayCents);

  Result queryMyOrders(Integer page, boolean heldOnly);
}
