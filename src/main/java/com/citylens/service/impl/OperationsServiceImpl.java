package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.entity.BusinessOutboxTask;
import com.citylens.enums.OutboxState;
import com.citylens.enums.ReservationState;
import com.citylens.mapper.BehaviorMapper;
import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.mapper.MessageMapper;
import com.citylens.mapper.SeckillReservationMapper;
import com.citylens.service.IOperationsService;
import com.citylens.service.ISeckillService;
import jakarta.annotation.Resource;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// Boot 4 使用 jakarta.annotation.Resource 注入 BehaviorMapper，保留原有按名称优先的装配规则。
@Service
public class OperationsServiceImpl implements IOperationsService {

  @Resource
  private BehaviorMapper behaviorMapper;

  @Resource
  private BusinessOutboxMapper businessOutboxMapper;

  @Resource
  private MessageMapper messageMapper;

  @Resource
  private SeckillReservationMapper seckillReservationMapper;

  @Resource
  private ISeckillService coordinator;

  @Override
  public Result queryReservationsForReview() {
    return coordinator.queryReservationsForReview();
  }

  @Override
  public Result querySeckillDeadLetters() {
    return Result.ok(seckillReservationMapper.selectDeadLetters());
  }

  @Override
  @Transactional(readOnly = true)
  public Result queryUnfinishedBusinessEvents(int page, int size, String state) {
    // 单页保留原来的 100 条上限，偏移量使用 long，避免大页码乘法溢出。
    if (page < 1 || size < 1 || size > 100) {
      return Result.fail("页码从 1 开始，每页允许 1 到 100 条");
    }
    // 空参数表示全部未完成状态。拼错状态时明确报错，防止把查询错误当作没有故障。
    String filter = null;
    if (state != null && !state.trim().isEmpty()) {
      filter = state.trim().toUpperCase(Locale.ROOT);
      if (!OutboxState.PENDING.matches(filter)
          && !OutboxState.SENDING.matches(filter)
          && !OutboxState.SENT.matches(filter)
          && !OutboxState.REVIEW.matches(filter)) {
        return Result.fail("仅支持 PENDING、SENDING、SENT、REVIEW");
      }
    }
    // 在同一只读事务中取分页和总数，减少并发消费导致两次查询看到不同批次的情况。
    return Result.ok(
        businessOutboxMapper.selectUnfinishedEvents(filter, (page - 1L) * size, size),
        businessOutboxMapper.countUnfinishedEvents(filter));
  }

  @Override
  public Result retryBusinessEvent(long eventId) {
    BusinessOutboxTask task = businessOutboxMapper.selectReviewEvent(eventId);
    if (task != null && "SECKILL_FULFILL".equals(task.getKind())) {
      long orderId = task.getAggregateId();
      if (ReservationState.REVIEW.matches(coordinator.queryReservationState(orderId))) {
        return coordinator.retryReservation(orderId);
      }
    }
    return businessOutboxMapper.retryReviewEvent(eventId) > 0
        ? Result.ok()
        : Result.fail("任务不在待核对状态");
  }

  @Override
  public Result queryMessageFailures() {
    return Result.ok(messageMapper.selectFailures());
  }

  @Override
  public Result queryUnsentAnalyticsEvents() {
    return Result.ok(behaviorMapper.selectUnsentEvents());
  }

  @Override
  public Result queryAnalyticsFailures() {
    return Result.ok(behaviorMapper.selectFailures());
  }

  @Override
  public Result retryAnalyticsEvent(String eventId) {
    return behaviorMapper.retryReviewEvent(eventId) > 0 ? Result.ok() : Result.fail("事件不在待核对状态");
  }

  @Override
  public Result queryInventoryReconciliationReport(long voucherId) {
    return coordinator.queryInventoryReconciliationReport(voucherId);
  }

  @Override
  public Result publishActivity(long voucherId) {
    return coordinator.publishActivity(voucherId);
  }

  @Override
  public Result recoverActivity(long voucherId) {
    return coordinator.recoverActivity(voucherId);
  }

  @Override
  public Result retryReservation(long orderId) {
    return coordinator.retryReservation(orderId);
  }

  @Override
  public Result markReservationFailedAndCompensateRedis(long orderId) {
    return coordinator.markReservationFailedAndCompensateRedis(orderId);
  }
}
