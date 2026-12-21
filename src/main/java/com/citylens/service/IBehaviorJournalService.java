package com.citylens.service;

import com.citylens.entity.BusinessOutboxTask;

/** 访问采集与持久订单分析事件的登记、投递。 */
public interface IBehaviorJournalService {
  void appendOrderBehaviorEvent(BusinessOutboxTask source);

  void recordShopVisit(long shopId, Long userId);

  /** 匿名访问可携带访客标识，登录后仅记录用户编号。 */
  void recordShopVisit(long shopId, Long userId, String visitorId);

  /** 返回采集事件号，不代表已发送或已落库；未启用采集时返回 null。 */
  String submitShopVisitEvent(long shopId, Long userId);

  /** 与原入口共用投递逻辑，访客标识用于去重，事件编号仍按每次访问独立生成。 */
  String submitShopVisitEvent(long shopId, Long userId, String visitorId);

  void relayAnalyticsOutboxBatch();

  void redriveMissingAnalyticsEvents();

  void refreshMetrics();
}
