package com.citylens.service;

import com.citylens.dto.Result;

/** 买家出示短期凭证，店员登录后在获授权的店铺核销。两端身份均来自各自的登录态。 */
public interface IVoucherRedemptionService {

  /** 仅向订单主人返回本次签发的原文，再次签发会使旧凭证失效。 */
  Result<String> issue(long orderId, long userId);

  /** 核销只使用店员身份、店铺和凭证，不信任客户端指定的订单归属。 */
  Result<?> redeem(long shopId, long operatorId, String token);
}
