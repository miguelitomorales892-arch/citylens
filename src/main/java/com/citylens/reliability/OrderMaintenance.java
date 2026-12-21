package com.citylens.reliability;

import com.citylens.service.IOrderLifecycleService;
import jakarta.annotation.Resource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// Boot 4 使用 jakarta.annotation.Resource 注入 IOrderLifecycleService，保留原有按名称优先的装配规则。
@Component
public class OrderMaintenance {
  @Resource
  private IOrderLifecycleService orderLifecycleService;

  @Scheduled(fixedDelay = 60000)
  public void expireOrdinaryOrders() {
    orderLifecycleService.expireOverdueOrders();
  }
}
