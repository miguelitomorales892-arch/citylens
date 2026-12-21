package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.mapper.InboxMapper;
import com.citylens.service.IInboxService;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 留下事件与跳转对象，不复制原文。查询时重新判断内容是否可见，删除后收件箱也不泄露正文。 */
@Service
@RequiredArgsConstructor
public class InboxServiceImpl implements IInboxService {
  private static final Set<String> KINDS =
      Set.of("LIKE", "FOLLOW", "COMMENT", "REPLY", "SECKILL", "FAILED", "REFUND");
  private final InboxMapper mapper;

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void send(
      String kind, String event, long recipient, long actor, long target, long source) {
    if (recipient == actor) {
      return;
    }
    if (!KINDS.contains(kind) || recipient <= 0 || event == null || event.isBlank()) {
      throw new IllegalArgumentException("无效的业务通知");
    }
    // 自增编号在提交前分配。将同一收件人的写入串行化，避免大编号先提交后小编号被续读游标跳过。
    mapper.serialize(recipient);
    mapper.send(kind, event, recipient, actor, target, source);
  }

  @Override
  public long unread(long recipient) {
    // 直接统计未读记录，避免重放或者两个设备同时点击时把独立计数器扣成负数。
    return mapper.unread(recipient);
  }

  @Override
  public Result<?> read(long recipient, long id) {
    return mapper.read(recipient, id) > 0 || mapper.owned(recipient, id) > 0
        ? Result.ok()
        : Result.fail("消息不存在");
  }

  @Override
  public Result<List<Map<String, Object>>> page(long recipient, String kind, long before) {
    if (kind == null || (!kind.isEmpty() && !KINDS.contains(kind)) || before < 0) {
      return Result.fail("消息分类或游标无效");
    }
    return Result.ok(mapper.page(recipient, kind, before == 0 ? Long.MAX_VALUE : before, 0));
  }
}
