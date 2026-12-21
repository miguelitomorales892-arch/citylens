package com.citylens.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.citylens.dto.Result;
import com.citylens.entity.BlogComments;
import java.util.List;
import java.util.Map;

// MyBatis-Plus 3.5.17 将 IService 移到 spring.service 包，继续复用原有的增删改查契约。
/**
 * 服务类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IBlogCommentsService extends IService<BlogComments> {
  /** 统一用 0 代表根层或初次翻页，避免暴露实体的状态、作者等可写字段。 */
  Result<Long> publish(long blogId, long user, long answerId, String content);

  Result<List<Map<String, Object>>> thread(long blogId, long user, long rootId, long before);

  Result<?> like(long id, long user, boolean active);

  /** 只比较可见根评论，普通回复继续在所属楼层展开。 */
  Result<List<Map<String, Object>>> hot(long blogId, long user, long before, long heat);

  Result<?> delete(long id, long user);
}
