package com.citylens.service;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** after 为 null 表示首次打开，0 表示从第一条记录开始补读。 */
public interface IInboxStreamService {
  SseEmitter subscribe(long recipient, String token, Long after);
}
