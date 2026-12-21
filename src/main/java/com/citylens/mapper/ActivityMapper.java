package com.citylens.mapper;

import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 行为次数按发生时间统计，订单转化按同一窗口内的建单记录追踪后续环节。 */
public interface ActivityMapper {

  /** shop 为 0 时统计全站。起止为毫秒时间戳，包含 start、不含 end，相邻两天不会重复计算零点。 */
  Map<String, Object> metrics(
      @Param("shop") long shop, @Param("start") long start, @Param("end") long end);

  /** 抢购受理时可能尚未建单，从券记录查询所属门店。未找到时返回空值，不能随意归入其他门店。 */
  Long voucherShop(@Param("voucher") long voucher);
}
