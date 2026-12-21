package com.citylens.reliability;

import com.citylens.dto.Result;
import com.citylens.service.IOperationsService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// Boot 4 使用 jakarta.annotation.Resource 注入 IOperationsService，保留原有按名称优先的装配规则。
@RestController
@RequestMapping("/ops")
public class OperationsController {
  @Resource
  private IOperationsService operationsService;

  @GetMapping("/seckill/tasks")
  public Result queryReservationsForReview() {
    return operationsService.queryReservationsForReview();
  }

  @GetMapping("/seckill/dead-letters")
  public Result querySeckillDeadLetters() {
    return operationsService.querySeckillDeadLetters();
  }

  @GetMapping("/outbox")
  public Result queryUnfinishedBusinessEvents(
      @RequestParam(name = "page", defaultValue = "1") int page,
      @RequestParam(name = "size", defaultValue = "100") int size,
      @RequestParam(name = "state", required = false) String state) {
    // 兼容原有无参调用，默认仍按 ID 升序展示前 100 条。核对人员可以单独查 REVIEW。
    return operationsService.queryUnfinishedBusinessEvents(page, size, state);
  }

  @PostMapping("/outbox/{id}/retry")
  public Result retryBusinessEvent(@PathVariable("id") long eventId) {
    return operationsService.retryBusinessEvent(eventId);
  }

  @GetMapping("/messages/failures")
  public Result queryMessageFailures() {
    return operationsService.queryMessageFailures();
  }

  @GetMapping("/analytics/outbox")
  public Result queryUnsentAnalyticsEvents() {
    return operationsService.queryUnsentAnalyticsEvents();
  }

  @GetMapping("/analytics/failures")
  public Result queryAnalyticsFailures() {
    return operationsService.queryAnalyticsFailures();
  }

  @PostMapping("/analytics/outbox/{eventId}/retry")
  public Result retryAnalyticsEvent(@PathVariable String eventId) {
    return operationsService.retryAnalyticsEvent(eventId);
  }

  @GetMapping("/seckill/{id}/reconcile")
  public Result queryInventoryReconciliationReport(@PathVariable("id") long voucherId) {
    return operationsService.queryInventoryReconciliationReport(voucherId);
  }

  @PostMapping("/seckill/{id}/publish")
  public Result publishActivity(@PathVariable("id") long voucherId) {
    return operationsService.publishActivity(voucherId);
  }

  @PostMapping("/seckill/{id}/recover")
  public Result recoverActivity(@PathVariable("id") long voucherId) {
    return operationsService.recoverActivity(voucherId);
  }

  @PostMapping("/seckill/requests/{id}/retry")
  public Result retryReservation(@PathVariable("id") long orderId) {
    return operationsService.retryReservation(orderId);
  }

  @PostMapping("/seckill/requests/{id}/fail")
  public Result markReservationFailedAndCompensateRedis(@PathVariable("id") long orderId) {
    return operationsService.markReservationFailedAndCompensateRedis(orderId);
  }
}
