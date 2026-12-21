package com.citylens.mapper;

import org.apache.ibatis.annotations.Param;

/** 只暴露双向查询和首次绑定，其他用户资料接口不返回邮箱。 */
public interface EmailMapper {
  Long owner(@Param("email") String email);

  boolean bound(@Param("userId") long userId);

  int bind(@Param("userId") long userId, @Param("email") String email);
}
