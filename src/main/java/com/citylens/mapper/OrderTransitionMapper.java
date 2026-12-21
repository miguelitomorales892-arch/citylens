package com.citylens.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 订单锁、条件更新和流水写入均绑定参数，操作说明不进入 SQL 拼接。 */
public interface OrderTransitionMapper {
  Integer lock(@Param("id") long id);

  int applied(@Param("id") long id, @Param("to") int to, @Param("ref") String ref);

  int advance(@Param("id") long id, @Param("from") int from, @Param("to") int to);

  int append(
      @Param("id") long id,
      @Param("from") Integer from,
      @Param("to") int to,
      @Param("reason") String reason,
      @Param("ref") String ref);

  List<Map<String, Object>> owned(@Param("id") long id, @Param("user") long user);
}
