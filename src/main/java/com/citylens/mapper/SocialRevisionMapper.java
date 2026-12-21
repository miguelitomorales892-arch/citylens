package com.citylens.mapper;

import java.util.Map;
import org.apache.ibatis.annotations.Param;

/** 用关系类型、操作人、目标组成版本键，让不同关系可以独立处理。 */
public interface SocialRevisionMapper {

  /** 只有真实关系发生变化时才调用，与关系增删和消息登记共用事务。返回值是影响行数。 */
  int advance(
      @Param("kind") String kind,
      @Param("user") long user,
      @Param("target") long target,
      @Param("active") boolean active);

  /** 一次读取当前版本、真实关系是否存在和点赞时间，避免将不同提交时刻的状态拼在一起。 */
  Map<String, Object> snapshot(
      @Param("kind") String kind, @Param("user") long user, @Param("target") long target);
}
