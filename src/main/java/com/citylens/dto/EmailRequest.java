package com.citylens.dto;

/** 发信时传用途，提交验证码时用途由服务端路由决定，忽略客户端指定的用途。 */
public record EmailRequest(String email, String purpose, String code) {
  // 防止打印请求对象时泄露登录凭据和收件人地址。
  @Override
  public String toString() {
    return "EmailRequest[已脱敏]";
  }
}
