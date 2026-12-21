package com.citylens.service;

/** 订单创建、支付和超时关闭。 */
public interface IOrderLifecycleService {
  /** 两种订单都需要创建事件。付款期限由实现类按待付状态设置，避免业务方只登记超时而漏记建单。 */
  void registerOrderCreatedEventAndDeadline(long orderId);

  void registerOrderPaidEvent(long orderId, long userId);

  void registerOrderClosedEvent(long orderId, long userId);

  boolean closeExpiredOrdinaryOrder(long orderId);

  void expireOverdueOrders();
}
