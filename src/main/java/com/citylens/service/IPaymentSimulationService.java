package com.citylens.service;

import com.citylens.dto.Result;

/** 仅隔离环境可用。登录身份来自后端，客户端只能选择异常场景，不能指定支付金额。 */
public interface IPaymentSimulationService {
  Result<?> run(long orderId, long userId, String scenario);
}
