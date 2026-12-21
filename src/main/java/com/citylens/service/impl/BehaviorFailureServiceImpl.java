package com.citylens.service.impl;

import com.citylens.mapper.BehaviorMapper;
import com.citylens.service.IBehaviorFailureService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

// Boot 4 使用 jakarta.annotation.Resource 注入 BehaviorMapper，保留原有按名称优先的装配规则。
@Service
public class BehaviorFailureServiceImpl implements IBehaviorFailureService {
  @Resource
  private BehaviorMapper behaviorMapper;

  @Override
  public void saveFailure(
      String topic, Integer partitionId, Long messageOffset, String payload, String reason) {
    behaviorMapper.insertFailure(topic, partitionId, messageOffset, payload, reason);
  }
}
