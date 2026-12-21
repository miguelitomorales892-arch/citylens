package com.citylens.service;

import com.citylens.dto.Result;

/** 仅订单本人可申请整笔退款；调用者不能传入金额、渠道或退款单号。 */
public interface IOrderRefundService {
  Result<?> refund(long orderId, long userId);
}
