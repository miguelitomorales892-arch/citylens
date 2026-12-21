package com.citylens.mapper;

import com.citylens.entity.Blog;
import com.citylens.entity.Shop;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface FavoriteMapper {
  Long lockTarget(@Param("type") String type, @Param("id") long id);

  void save(@Param("owner") long owner, @Param("type") String type, @Param("id") long id);

  void remove(@Param("owner") long owner, @Param("type") String type, @Param("id") long id);

  long count(@Param("owner") long owner, @Param("type") String type);

  List<Long> savedIds(
      @Param("owner") long owner, @Param("type") String type, @Param("ids") List<Long> ids);

  List<Shop> shops(
      @Param("owner") long owner, @Param("offset") long offset, @Param("size") int size);

  List<Blog> blogs(
      @Param("owner") long owner, @Param("offset") long offset, @Param("size") int size);
}
