package com.citylens.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 已落库订单归还库存的凭据独立于预约记录，避免把支付退款误当成秒杀履约失败。 */
public interface StockReleaseMapper {

  /** 只挑选能证明身份一致的终态订单。查询结果仅用于调度，执行时必须重新加锁校验。 */
  List<Long> candidates(@Param("voucherId") long voucherId);

  Map<String, Object> lockEligible(
      @Param("orderId") long orderId, @Param("voucherId") long voucherId);

  Integer lockStock(@Param("voucherId") long voucherId);

  Map<String, Object> lockRelease(@Param("orderId") long orderId);

  /** 库存条件更新与首次登记在同一事务中完成，任一步失败都要回滚。 */
  int restore(@Param("voucherId") long voucherId);

  int record(
      @Param("orderId") long orderId,
      @Param("voucherId") long voucherId,
      @Param("reason") String reason,
      @Param("beforeStock") int before,
      @Param("afterStock") int after);

  /** 只有首次确认 Redis 成功才记录单笔前后值，重复确认不能改写历史。 */
  int finish(
      @Param("orderId") long orderId,
      @Param("redisBefore") int before,
      @Param("redisAfter") int after);

  /** 仅在活动已按数据库库存重新发布后调用，避免对重建后的 Redis 再做增量补偿。 */
  int rebuilt(@Param("voucherId") long voucherId);

  /** MySQL 口径包含所有已经归还的记录，无论 Redis 同步是否完成。 */
  long released(@Param("voucherId") long voucherId);

  /** 只读差异清单同时保留已处理的流水，供对比处理前后库存。 */
  List<Map<String, Object>> details(@Param("voucherId") long voucherId);
}
