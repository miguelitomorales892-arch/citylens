package com.citylens.service;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 秒杀履约状态订阅，调用方从当前登录上下文取得用户 ID。 */
public interface IReservationStreamService {

  /**
   * 返回当前用户的进度流。订单不存在或不属于本人时统一返回 null，避免泄露他人的订单信息。 绑定本次请求使用的登录令牌，不能因同一账号在其他设备仍登录而继续推送。
   *
   * @throws java.util.concurrent.RejectedExecutionException 当前实例已达到连接上限或正在关闭
   */
  SseEmitter subscribe(long orderId, long userId, String token);
}
