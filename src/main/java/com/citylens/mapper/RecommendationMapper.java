package com.citylens.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 先按热度、地理位置和兴趣品类分别筛选候选，再交给服务层做个性化排序。 */
public interface RecommendationMapper {

  /** 近七天的毫秒范围包含 start、不含 end。位置或兴趣缺失时跳过对应查询，避免把未知距离当成零米。 */
  List<Map<String, Object>> candidates(
      @Param("types") List<Long> types,
      @Param("x") Double x,
      @Param("y") Double y,
      @Param("start") long start,
      @Param("end") long end);
}
