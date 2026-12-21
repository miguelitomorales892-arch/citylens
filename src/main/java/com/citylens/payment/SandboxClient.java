package com.citylens.payment;

import java.util.Map;

/** 将外部渠道限制在适配器内。测试可替换网络调用，业务金额始终使用整数分。 */
public interface SandboxClient {
  String page(String paymentNo, long cents);

  Trade query(String paymentNo);

  boolean close(String paymentNo);

  boolean refund(String paymentNo, String refundNo, long cents);

  boolean verify(Map<String, String> params);

  /** 渠道查询结果必须再次与本地支付单、订单快照核对，不能只看支付状态。 */
  record Trade(String paymentNo, String tradeNo, long cents, String status) {}
}
