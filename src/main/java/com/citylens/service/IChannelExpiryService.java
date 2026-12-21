package com.citylens.service;

/** 超时关单前核对渠道结果。仅在确认可以继续时放行，订单最终状态仍由关单事务裁决。 */
public interface IChannelExpiryService {
  boolean mayClose(long orderId);
}
