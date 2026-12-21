package com.citylens.service;

import java.sql.Timestamp;

/** 业务事件写入与事务提交后的缓存通知。 */
public interface IBusinessOutboxService {
  void appendBusinessEvent(String kind, long aggregateId, Long userId);

  void appendMediaDeletionEvent(String path, long userId);

  void appendShopCacheInvalidation(long shopId);

  /** 以店铺为粒度，提交后刷新券目录，并保留可重试的失效任务。 */
  void appendVoucherListInvalidation(long shopId);

  /** 保存受影响的分类，迁店后仍能找到旧分类并清理其位置索引。 */
  void appendGeoInvalidation(long typeId);

  void appendOrderExpirationEvent(long orderId, Long userId, Timestamp deadline);

  void relayOutboxBatch();
}
