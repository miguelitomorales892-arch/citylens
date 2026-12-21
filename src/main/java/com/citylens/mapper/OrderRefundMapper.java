package com.citylens.mapper;

import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 每次使用前先锁对应订单，核销、退款和支付复用同一把订单行锁。 */
public interface OrderRefundMapper {
  Map<String, Object> lock(@Param("id") long id);

  int create(
      @Param("id") long id,
      @Param("refund") String refund,
      @Param("payment") String payment,
      @Param("cents") long cents);

  int retry(@Param("id") long id);

  int finish(@Param("id") long id, @Param("attempt") int attempt, @Param("state") String state);
}
