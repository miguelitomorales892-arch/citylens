package com.citylens.service;

import com.citylens.dto.Result;
import java.util.Map;

/** 浏览器只能发起本人的付款和查询。通知入口由渠道签名认证。 */
public interface ISandboxPaymentService {
  boolean enabled();

  Result<?> start(long orderId, long userId);

  Result<?> query(long orderId, long userId);

  String notifyPayment(Map<String, String> params);
}
