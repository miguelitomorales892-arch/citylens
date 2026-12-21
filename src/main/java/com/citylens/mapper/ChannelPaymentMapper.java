package com.citylens.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 支付单的创建、查询和事务内加锁。所有参数使用显式名称与 XML 绑定，金额统一按分传递。 */
public interface ChannelPaymentMapper {
  /** 一次批量读取本页有真实支付记录或可重查原退款的订单，避免逐行发起查询。 */
  List<Long> refundable(@Param("ids") List<Long> ids, @Param("channel") String channel);

  /** 首次写入返回 1，重复创建返回 0。调用方必须复查已存在的记录与本次请求是否一致。 */
  int create(
      @Param("id") long id,
      @Param("channel") String channel,
      @Param("paymentNo") String paymentNo,
      @Param("cents") long cents);

  /** 只读查询，不占用后续状态变更需要的排他行锁。 */
  Map<String, Object> find(@Param("id") long id);

  /** 在同一事务内依次锁订单、锁支付单，再根据最新状态判断是否需要更新。 */
  Map<String, Object> lock(@Param("id") long id);

  /** 查单暂未返回渠道流水号时保留先前确认的值，不能让空数据覆盖支付凭证。 */
  int update(@Param("id") long id, @Param("state") String state, @Param("tradeNo") String tradeNo);

  /** 读取订单归属、应付快照和截止时间，支付确认与关单共用订单行锁。 */
  Map<String, Object> lockOrder(@Param("id") long id);
}
