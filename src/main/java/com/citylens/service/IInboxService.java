package com.citylens.service;

import com.citylens.dto.Result;
import java.util.List;
import java.util.Map;

/** 站内消息的事件键来自业务事务。列表和已读操作需要当前登录用户，禁止外部伪造收件人。 */
public interface IInboxService {
  void send(String kind, String event, long recipient, long actor, long target, long source);

  long unread(long recipient);

  Result<?> read(long recipient, long id);

  Result<List<Map<String, Object>>> page(long recipient, String kind, long before);
}
