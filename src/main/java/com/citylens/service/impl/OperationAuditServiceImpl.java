package com.citylens.service.impl;

import com.citylens.mapper.OperationAuditMapper;
import com.citylens.service.IOperationAuditService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

// Boot 4 使用 jakarta.annotation.Resource 注入 OperationAuditMapper，保留原有按名称优先的装配规则。
@Service
public class OperationAuditServiceImpl implements IOperationAuditService {
  @Resource
  private OperationAuditMapper operationAuditMapper;

  @Override
  public void recordAudit(Long userId, String method, String path, Integer httpStatus) {
    operationAuditMapper.insertAudit(userId, method, path, httpStatus);
  }
}
