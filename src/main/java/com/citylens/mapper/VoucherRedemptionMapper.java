package com.citylens.mapper;

import com.citylens.entity.VoucherOrder;
import org.apache.ibatis.annotations.Param;

/** 核销与退款共用同一把订单行锁。只有凭证摘要会进入 SQL 参数。 */
public interface VoucherRedemptionMapper {

  VoucherOrder lockOrder(@Param("id") long orderId);

  boolean issued(@Param("id") long orderId);

  int issue(@Param("id") long orderId, @Param("shop") long shopId, @Param("hash") String tokenHash);

  int renew(@Param("id") long orderId, @Param("shop") long shopId, @Param("hash") String tokenHash);

  /** 只用于定位订单，最终能否核销必须等获得订单锁后重新判断。 */
  Long locate(@Param("hash") String tokenHash);

  Long lockOperator(@Param("shop") long shopId, @Param("operator") long operatorId);

  int consume(
      @Param("id") long orderId,
      @Param("shop") long shopId,
      @Param("hash") String tokenHash,
      @Param("operator") long operatorId);
}
