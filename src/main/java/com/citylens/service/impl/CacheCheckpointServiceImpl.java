package com.citylens.service.impl;

import com.citylens.mapper.CacheCheckpointMapper;
import com.citylens.service.ICacheCheckpointService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

// Boot 4 使用 jakarta.annotation.Resource 注入 CacheCheckpointMapper，保留原有按名称优先的装配规则。
@Service
public class CacheCheckpointServiceImpl implements ICacheCheckpointService {
  @Resource
  private CacheCheckpointMapper cacheCheckpointMapper;

  @Override
  public void saveCheckpoint(
      String destination, Long batchId, String binlogFile, Long binlogOffset, Long eventTimeMs) {
    cacheCheckpointMapper.saveCheckpoint(
        destination, batchId, binlogFile, binlogOffset, eventTimeMs);
  }
}
