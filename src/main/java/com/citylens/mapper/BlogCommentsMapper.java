package com.citylens.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.citylens.entity.BlogComments;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;

/**
 * Mapper 接口
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface BlogCommentsMapper extends BaseMapper<BlogComments> {

  /** 回复、点赞及删除先锁定评论，再核验该条记录的笔记归属和当前状态。 */
  Map<String, Object> lock(@Param("id") long id);

  /** 仅当发布或删除确实改变了可见评论数时，同事务调整笔记上的评论总数。 */
  int increment(@Param("blogId") long blogId, @Param("delta") int delta);

  int hide(@Param("id") long id, @Param("user") long user);

  /** 增删点赞关系的影响行数决定是否调整计数，重复请求不重复加减。 */
  int addLike(@Param("id") long id, @Param("user") long user);

  int removeLike(@Param("id") long id, @Param("user") long user);

  /** 用热度和编号组成严格排序，分数相同的评论也可以继续翻页。 */
  List<Map<String, Object>> hot(
      @Param("blogId") long blogId,
      @Param("user") long user,
      @Param("before") long before,
      @Param("heat") long heat);

  int setCount(@Param("id") long id, @Param("delta") int delta);

  /** rootId 为零时读根评论，否则读该根下的所有层级。下一页排除上一页最后一条的编号。 */
  List<Map<String, Object>> page(
      @Param("blogId") long blogId,
      @Param("rootId") long rootId,
      @Param("before") long before,
      @Param("user") long user,
      @Param("limit") int limit);
}
