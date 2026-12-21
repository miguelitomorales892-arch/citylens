package com.citylens.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 增量信号只保存计算需要的事实，查询时根据当前策略处理撤销和时间范围。 */
public interface InterestMapper {

  /** 与行为落库同事务调用。重复事件或无法归属的行为不会新增记录。 */
  int capture(@Param("eventId") String eventId);

  /** 以单个用户为范围补齐缺失的事件，避免重新累计已经存在的记录。 */
  int rebuild(@Param("user") long user);

  /** 比对原始行为与增量记录时使用相同的毫秒时间范围，包含 start，不含 end。 */
  List<Map<String, Object>> signals(
      @Param("user") long user,
      @Param("start") long start,
      @Param("end") long end,
      @Param("raw") boolean raw);
}
