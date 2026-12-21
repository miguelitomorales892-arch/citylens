package com.citylens.auth;

/**
 * 验证码投递接口。业务层管理用途、有效期、次数与一次性消费，发送端仅负责交付。
 *
 * <p>隔离测试可以替换这个接口捕获验证码，后续接入短信时也可以提供独立实现。
 *
 * <p>发送失败时抛出不含验证码、地址或凭据的异常，供业务层撤销本次发送，避免用户拿不到验证码却仍被告知成功。
 */
@FunctionalInterface
public interface VerificationSender {
  void send(String email, String code);
}
