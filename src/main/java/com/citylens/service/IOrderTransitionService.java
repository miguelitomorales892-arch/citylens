package com.citylens.service;

import com.citylens.dto.Result;
import com.citylens.enums.OrderStatus;

/** 迁移接口只给内部业务调用。客户端没有任意设置订单状态的接口。 */
public interface IOrderTransitionService {
  boolean move(long orderId, OrderStatus from, OrderStatus to, String reason, String reference);

  // 既有下单、支付和关单已经完成条件写入，在原事务中追加同样的操作轨迹。
  void record(long orderId, OrderStatus from, OrderStatus to, String reason, String reference);

  Result<?> history(long orderId, long userId);
}
