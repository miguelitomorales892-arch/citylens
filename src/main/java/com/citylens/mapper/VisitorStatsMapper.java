package com.citylens.mapper;

import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 用事件发生时间查询半开区间，数据库连接的默认时区不参与跨日计算。 */
public interface VisitorStatsMapper {
  Map<String, Object> summary(
      @Param("shop") long shop, @Param("start") long start, @Param("end") long end);
}
