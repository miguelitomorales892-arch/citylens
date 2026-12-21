package com.citylens.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 分页挑选巡检对象，实际修复时仍以持久表中的当前事实为准。 */
public interface ConsistencyMapper {

  /** 按类型使用各自的游标，返回 scan_id、user_id、target_id，下一批从末条编号之后继续。 */
  List<Map<String, Object>> batch(
      @Param("kind") String kind, @Param("after") long after, @Param("limit") int limit);

  /** 同一条查询对照当前点赞总数和按历史基线、真实点赞关系算出的期望值。 */
  Map<String, Object> totals(@Param("id") long id);

  /** 调用方需先锁定笔记，与正常点赞使用相同的行锁，避免把新写入覆盖为旧快照。 */
  int correct(@Param("id") long id);

  long unread(@Param("id") long id);

  int audit(
      @Param("kind") String kind,
      @Param("user") long user,
      @Param("target") long target,
      @Param("before") String before,
      @Param("after") String after,
      @Param("state") String state,
      @Param("attempts") int attempts);
}
