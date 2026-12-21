package com.citylens.service;

import com.citylens.dto.Result;

/** 仅允许已经验证来源的渠道适配器调用。回调和查单均须核对支付单及金额后入账。 */
public interface IPaymentPostingService {
  Result<?> settle(long id, String channel, String paymentNo, String tradeNo, long cents);
}
