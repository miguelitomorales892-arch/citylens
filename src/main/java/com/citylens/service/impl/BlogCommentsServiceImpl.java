package com.citylens.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.dto.Result;
import com.citylens.entity.BlogComments;
import com.citylens.mapper.BlogCommentsMapper;
import com.citylens.mapper.BlogMapper;
import com.citylens.service.IActivityService;
import com.citylens.service.IBlogCommentsService;
import com.citylens.service.IInboxService;
import jakarta.annotation.Resource;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class BlogCommentsServiceImpl extends ServiceImpl<BlogCommentsMapper, BlogComments>
    implements IBlogCommentsService {
  @Resource
  private IInboxService inbox;

  @Resource
  private IActivityService activity;

  @Resource
  private BlogMapper blogs;

  // 开发环境默认没有业务词库。运营配置逗号分隔的禁用词后才拦截，避免示例词误伤正常评论。
  @Value("${citylens.comments.blocked-words:}")
  private String blocked;

  @Override
  @Transactional
  public Result<Long> publish(long blogId, long user, long answerId, String content) {
    String text = content == null ? "" : content.strip();
    if (text.isEmpty() || text.codePointCount(0, text.length()) > 255 || answerId < 0) {
      return Result.fail("请输入 1 到 255 个字符");
    }
    if (Arrays.stream(blocked.split(","))
        .map(String::strip)
        .filter(w -> !w.isEmpty())
        .anyMatch(text::contains)) {
      return Result.fail("请修改评论中的受限内容");
    }
    // 发布和删除都先锁笔记。这样更新评论总数时不会与删除线程反向等待。
    var locked = blogs.selectIdForUpdate(blogId);
    if (locked.isEmpty()) {
      return Result.fail("笔记不存在");
    }
    BlogComments item =
        new BlogComments()
            .setBlogId(blogId)
            .setUserId(user)
            .setContent(text)
            .setLiked(0)
            .setStatus(0)
            .setAnswerId(answerId)
            .setParentId(0L);
    if (answerId != 0) {
      Map<String, Object> parent = baseMapper.lock(answerId);
      if (!visible(parent) || number(parent, "blog_id") != blogId) {
        return Result.fail("无法回复这条评论");
      }
      // 楼层始终指向同一个根，但被回复人来自直接上级。即使嵌套多级，也能用一次分页查出整楼。
      long root = number(parent, "parent_id");
      item.setParentId(root == 0 ? answerId : root).setReplyUserId(number(parent, "user_id"));
    }
    if (baseMapper.insert(item) != 1 || baseMapper.increment(blogId, 1) != 1) {
      throw new IllegalStateException("新增评论和计数必须同时提交");
    }
    // 根评论通知笔记作者，楼中楼只通知被直接回复的人，避免整楼收到同一条提醒。
    long recipient = answerId == 0 ? number(locked.getFirst(), "user_id") : item.getReplyUserId();
    inbox.send(
        answerId == 0 ? "COMMENT" : "REPLY",
        "comment:" + item.getId(),
        recipient,
        user,
        blogId,
        item.getId());
    // 评论归属来自已锁定的笔记。同一条评论只登记一次，不把正文写入 Kafka。
    long shop = number(locked.getFirst(), "shop_id");
    if (shop > 0) {
      activity.record("COMMENT", shop, user, blogId, item.getId().toString());
    }
    return Result.ok(item.getId());
  }

  @Override
  public Result<List<Map<String, Object>>> thread(
      long blogId, long user, long rootId, long before) {
    if (blogId <= 0 || rootId < 0 || before < 0) {
      return Result.fail("评论分页参数无效");
    }
    // 原表的时间精度是秒。同秒内多次提交会并列，改用唯一递增主键作为排他游标。
    return Result.ok(
        baseMapper.page(blogId, rootId, before == 0 ? Long.MAX_VALUE : before, user, 10));
  }

  @Override
  @Transactional
  public Result<?> like(long id, long user, boolean active) {
    if (!visible(baseMapper.lock(id))) {
      return Result.fail("评论已不可用");
    }
    // 先以评论、用户的联合主键确定是否发生变化，只有实际插入或删除才调整计数。
    int changed = active ? baseMapper.addLike(id, user) : baseMapper.removeLike(id, user);
    if (changed > 0 && baseMapper.setCount(id, active ? 1 : -1) != 1) {
      throw new IllegalStateException("评论点赞数不一致");
    }
    return Result.ok();
  }

  @Override
  @Transactional
  public Result<?> delete(long id, long user) {
    BlogComments item = baseMapper.selectById(id);
    if (item == null
        || item.getUserId() != user
        || blogs.selectIdForUpdate(item.getBlogId()).isEmpty()) {
      return Result.fail("无权删除这条评论");
    }
    // 删除时保留父子编号，清空正文，子回复仍有上下文。状态条件避免重复请求再扣一次。
    if (baseMapper.hide(id, user) != 1) {
      return Result.fail("评论已不可用");
    }
    if (baseMapper.increment(item.getBlogId(), -1) != 1) {
      throw new IllegalStateException("评论计数不一致");
    }
    return Result.ok();
  }

  @Override
  public Result<List<Map<String, Object>>> hot(long blogId, long user, long before, long heat) {
    if (blogId <= 0 || before < 0 || heat < 0 || (before == 0 && heat != 0)) {
      return Result.fail("请按上一页的末条热度和编号翻页");
    }
    // 每页从同一次查询的持久化数据计算分数，避免对已被隐藏的内容继续展示旧榜单。
    return Result.ok(baseMapper.hot(blogId, user, before, heat));
  }

  private static boolean visible(Map<String, Object> row) {
    return row != null && number(row, "status") == 0;
  }

  private static long number(Map<String, Object> row, String key) {
    return ((Number) row.get(key)).longValue();
  }
}
