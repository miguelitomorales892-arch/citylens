package com.citylens.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.citylens.entity.VoucherOrder;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/**
 * Mapper 接口
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface VoucherOrderMapper extends BaseMapper<VoucherOrder> {

  Long countByOrderId(@Param("orderId") Long orderId);

  Long countByVoucherId(@Param("voucherId") Long voucherId);

  List<Long> selectExpiredOrdinaryOrders();

  // 在调用外部渠道前判断是否真的到期，避免提前送达的延迟消息关闭尚能付款的交易。
  boolean due(@Param("orderId") Long orderId);

  int initializeDeadline(
      @Param("timeoutMinutes") Integer timeoutMinutes, @Param("orderId") Long orderId);

  Map<String, Object> selectDeadline(@Param("orderId") Long orderId);

  List<Map<String, Object>> selectExpiryStateForUpdate(@Param("orderId") Long orderId);

  int closeExpiredOrder(@Param("orderId") Long orderId);

  int insertOrdinarySlot(@Param("userId") Long userId, @Param("voucherId") Long voucherId);

  List<Map<String, Object>> lockOrdinarySlot(
      @Param("userId") Long userId, @Param("voucherId") Long voucherId);

  int insertEventHistory(
      @Param("eventId") Long eventId,
      @Param("orderId") Long orderId,
      @Param("eventType") String eventType,
      @Param("occurredAt") Timestamp occurredAt);

  List<Map<String, Object>> selectBehaviorSnapshot(@Param("orderId") Long orderId);
}
