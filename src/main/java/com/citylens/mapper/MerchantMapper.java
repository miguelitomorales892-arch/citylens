package com.citylens.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 按登录用户列出有权查看的门店，统计查询使用服务层校验过的单个店铺编号。 */
public interface MerchantMapper {

  List<Map<String, Object>> shops(@Param("user") long user);

  /** 返回最近一次行为的时间，以及模拟支付、沙箱支付和免费领取的数量。 */
  Map<String, Object> extra(
      @Param("shop") long shop, @Param("start") long start, @Param("end") long end);

  /** 时间窗口包含 start、不含 end，和看板统计使用同一组业务发生时间。 */
  long pending(@Param("shop") long shop, @Param("start") long start, @Param("end") long end);
}
