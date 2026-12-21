package com.citylens.auth;

/** 保留手机验证入口。将来接短信供应商时实现此接口，避免把手机验证码投递到邮件通道。 */
@FunctionalInterface
public interface SmsVerificationSender {
  void send(String phone, String code);
}
