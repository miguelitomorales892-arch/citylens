package com.citylens.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 数据访问接口，SQL 统一维护在对应的 Mapper XML 中。 */
public interface BehaviorMapper {

  List<Map<String, Object>> selectUnsentEvents();

  List<Map<String, Object>> selectFailures();

  int retryReviewEvent(@Param("eventId") String eventId);

  int insertFailure(
      @Param("topic") String topic,
      @Param("partitionId") Integer partitionId,
      @Param("messageOffset") Long messageOffset,
      @Param("payload") String payload,
      @Param("reason") String reason);

  /** 原始事件和扩展字段一次写入。保留第一版事件缺失的可空字段，重放时按原版本核对。 */
  int insertEvent(
      @Param("eventId") String eventId,
      @Param("shopId") Long shopId,
      @Param("userId") Long userId,
      @Param("action") String action,
      @Param("occurredAtMs") Long occurredAtMs,
      @Param("bucketMs") Long bucketMs,
      @Param("schemaVersion") int schemaVersion,
      @Param("source") String source,
      @Param("objectId") Long objectId,
      @Param("visitorId") String visitorId);

  Map<String, Object> selectEvent(@Param("eventId") String eventId);

  int accumulateBucket(
      @Param("shopId") Long shopId,
      @Param("bucketMs") Long bucketMs,
      @Param("visits") Integer visits,
      @Param("orders") Integer orders,
      @Param("payments") Integer payments);

  int insertVisitUser(
      @Param("shopId") Long shopId, @Param("userId") Long userId, @Param("bucketMs") Long bucketMs);

  List<Map<String, Object>> selectRanking(
      @Param("uvFromMs") Long uvFromMs,
      @Param("uvToMs") Long uvToMs,
      @Param("bucketFromMs") Long bucketFromMs,
      @Param("bucketToMs") Long bucketToMs,
      @Param("limit") Integer limit);

  int insertOutboxEvent(
      @Param("eventId") String eventId,
      @Param("shopId") Long shopId,
      @Param("payload") String payload);

  List<String> selectClaimableEvents(@Param("limit") int limit);

  List<Map<String, Object>> lockClaimableEvents(@Param("ids") List<String> ids);

  int claimEvents(@Param("leaseOwner") String leaseOwner, @Param("ids") List<String> ids);

  int renewLease(@Param("eventId") String eventId, @Param("leaseOwner") String leaseOwner);

  int markSent(@Param("eventId") String eventId, @Param("leaseOwner") String leaseOwner);

  int recordSendFailure(
      @Param("state") String state,
      @Param("attempts") Integer attempts,
      @Param("lastError") String lastError,
      @Param("delaySeconds") Long delaySeconds,
      @Param("eventId") String eventId,
      @Param("leaseOwner") String leaseOwner);

  List<String> selectMissingEvents();

  List<String> lockMissingEvents(@Param("ids") List<String> ids);

  int redriveMissingEvents(@Param("ids") List<String> ids);

  Long countPendingEvents();

  Long countReviewEvents();
}
