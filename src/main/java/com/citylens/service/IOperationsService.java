package com.citylens.service;

import com.citylens.dto.Result;

public interface IOperationsService {
  Result queryReservationsForReview();

  Result querySeckillDeadLetters();

  /** 按未完成状态筛选，再从第 1 页开始分页，返回数据和同条件的记录总数。 */
  Result queryUnfinishedBusinessEvents(int page, int size, String state);

  Result retryBusinessEvent(long eventId);

  Result queryMessageFailures();

  Result queryUnsentAnalyticsEvents();

  Result queryAnalyticsFailures();

  Result retryAnalyticsEvent(String eventId);

  Result queryInventoryReconciliationReport(long voucherId);

  Result publishActivity(long voucherId);

  Result recoverActivity(long voucherId);

  Result retryReservation(long orderId);

  Result markReservationFailedAndCompensateRedis(long orderId);
}
