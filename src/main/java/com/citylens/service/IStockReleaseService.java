package com.citylens.service;

/** 修复已经建单并且最终取消或退款的秒杀库存，返回本轮完成两端确认的订单数。 */
public interface IStockReleaseService {
  int reconcile(long voucherId);
}
