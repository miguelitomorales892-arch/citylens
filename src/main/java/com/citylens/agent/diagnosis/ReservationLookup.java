package com.citylens.agent.diagnosis;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 仅在已知活动券时使用 uq_seckill_voucher_user 点查。失败记录不在该键中。 */
@Mapper
public interface ReservationLookup {
  @Select(
      """
      SELECT order_id FROM tb_seckill_reservation
      WHERE voucher_id=#{voucher} AND active_user=#{buyer} AND user_id=#{buyer}
      """)
  Long active(@Param("voucher") long voucher, @Param("buyer") long buyer);
}
