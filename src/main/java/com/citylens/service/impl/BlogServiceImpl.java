package com.citylens.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.dto.Result;
import com.citylens.dto.ScrollResult;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Blog;
import com.citylens.entity.User;
import com.citylens.mapper.BlogMapper;
import com.citylens.mapper.ShopMapper;
import com.citylens.mapper.SocialRevisionMapper;
import com.citylens.service.IActivityService;
import com.citylens.service.IBlogService;
import com.citylens.service.IBusinessOutboxService;
import com.citylens.service.IFollowService;
import com.citylens.service.IInboxService;
import com.citylens.service.IMediaService;
import com.citylens.service.IUserService;
import com.citylens.utils.RedisConstants;
import com.citylens.utils.SystemConstants;
import com.citylens.utils.UserHolder;
import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
// Boot 4 使用 jakarta.annotation.Resource 注入 ShopMapper，保留原有按名称优先的装配规则。
/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {
  @Resource
  private IInboxService inbox;

  @Resource
  private IActivityService activity;

  @Resource
  private ShopMapper shopMapper;

  @Resource
  private IUserService userService;

  @Resource
  private StringRedisTemplate stringRedisTemplate;

  @Resource
  private IFollowService followService;

  @Resource
  private TransactionTemplate transactions;

  @Resource
  private IBusinessOutboxService outbox;

  @Resource
  private SocialRevisionMapper revisions;

  @Resource
  private IMediaService media;

  @Override
  public Result queryHotBlog(Integer current) {
    // 根据用户查询
    Page<Blog> page =
        query()
            .orderByDesc("liked")
            .orderByDesc("id")
            .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
    // 获取当前页数据
    List<Blog> records = page.getRecords();
    enrich(records);
    return Result.ok(records);
  }

  @Override
  public Result queryBlogById(Long id) {
    // 1.查询blog
    Blog blog = getById(id);
    if (blog == null) {
      return Result.fail("笔记不存在！");
    }
    // 2.查询blog有关的用户
    queryBlogUser(blog);
    // 3.查询blog是否被点赞
    isBlogLiked(blog);
    return Result.ok(blog);
  }

  private void isBlogLiked(Blog blog) {
    // 1.获取登录用户
    UserDTO user = UserHolder.getUser();
    if (user == null) {
      // 用户未登录，无需查询是否点赞
      return;
    }
    blog.setIsLike(baseMapper.countLike(blog.getId(), user.getId()) > 0);
  }

  @Override
  public Result likeBlog(Long id) {
    return updateLike(id, null);
  }

  @Override
  public Result setBlogLike(Long id, boolean liked) {
    return updateLike(id, liked);
  }

  private Result updateLike(Long id, Boolean requested) {
    long user = UserHolder.getUser().getId();
    return transactions.execute(
        tx -> {
          var locked = baseMapper.selectIdForUpdate(id);
          if (locked.isEmpty()) {
            return Result.fail("笔记不存在");
          }
          boolean current = baseMapper.countLike(id, user) > 0;
          boolean desired = requested == null ? !current : requested;
          if (current == desired) {
            return Result.ok();
          }
          if (desired) {
            baseMapper.insertLike(id, user);
            baseMapper.incrementLikes(id);
          } else {
            baseMapper.deleteLike(id, user);
            baseMapper.decrementLikes(id);
          }
          // 仅真实变更才推进版本，关系、版本与异步任务一起提交，取消后也保留最后一次版本。
          revisions.advance("LIKE", user, id, desired);
          // 取消后再赞是新的互动，不能只按用户和笔记去重。事务内读回新版本作为本次事件编号。
          if (desired) {
            long author = ((Number) locked.getFirst().get("user_id")).longValue();
            Object revision = revisions.snapshot("LIKE", user, id).get("revision");
            // 统计新增互动次数。再次点赞使用新的业务版本，取消对当前关系的影响由关系表记录。
            long shop = ((Number) locked.getFirst().get("shop_id")).longValue();
            if (shop > 0) {
              activity.record(
                  "LIKE",
                  shop,
                  user,
                  id,
                  Long.toString(user, 36) + ":" + Long.toString(id, 36) + ":" + revision);
            }
            inbox.send("LIKE", user + ":" + id + ":" + revision, author, user, id, id);
          }
          outbox.appendBusinessEvent("LIKE", id, user);
          return Result.ok();
        });
  }

  @Override
  public Result queryBlogLikes(Long id) {
    List<Long> ids = baseMapper.selectFirstLikeUserIds(id);
    if (ids.isEmpty()) {
      return Result.ok(Collections.emptyList());
    }
    String idStr = StrUtil.join(",", ids);
    // 3.根据用户id查询用户 WHERE id IN ( 5 , 1 ) ORDER BY FIELD(id, 5, 1)
    List<UserDTO> userDTOS =
        userService.query().in("id", ids).last("ORDER BY FIELD(id," + idStr + ")").list().stream()
            .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
            .collect(Collectors.toList());
    // 4.返回
    return Result.ok(userDTOS);
  }

  @Override
  @Transactional
  public Result saveBlog(Blog blog) {
    // 1.获取登录用户
    UserDTO user = UserHolder.getUser();
    blog.setUserId(user.getId());
    if (blog.getImages() == null) {
      blog.setImages("");
    }
    if (blog.getImages().length() > 2048
        || (!blog.getImages().isEmpty() && blog.getImages().split(",").length > 9)) {
      return Result.fail("图片数量或路径长度无效");
    }
    if (!media.lockOwnedImages(blog.getImages(), user.getId())) {
      return Result.fail("图片不存在、不属于当前账号或正在删除");
    }
    blog.setId(null);
    blog.setLiked(0);
    blog.setComments(0);
    blog.setCreateTime(null);
    blog.setUpdateTime(null);
    if (blog.getTitle() == null
        || blog.getTitle().trim().isEmpty()
        || blog.getTitle().length() > 255
        || blog.getContent() == null
        || blog.getContent().length() > 10000
        || blog.getShopId() == null
        || shopMapper.countByShopId(blog.getShopId()) == 0) {
      return Result.fail("笔记内容或关联店铺无效");
    }
    // 2.保存探店笔记
    boolean isSuccess = save(blog);
    if (!isSuccess) {
      return Result.fail("新增笔记失败!");
    }
    media.attach(blog.getId(), blog.getImages());
    outbox.appendBusinessEvent("FEED", blog.getId(), user.getId());
    return Result.ok(blog.getId());
  }

  @Override
  public Result queryBlogOfFollow(Long max, Integer offset) {
    // 1.获取当前用户
    Long userId = UserHolder.getUser().getId();
    // 2.查询收件箱 ZREVRANGEBYSCORE key Max Min LIMIT offset count
    String key = RedisConstants.FEED_KEY + userId;
    Set<ZSetOperations.TypedTuple<String>> typedTuples =
        stringRedisTemplate.opsForZSet().reverseRangeByScoreWithScores(key, 0, max, offset, 2);
    // 3.非空判断
    if (typedTuples == null || typedTuples.isEmpty()) {
      return Result.ok();
    }
    // 4.解析数据：blogId、minTime（时间戳）、offset
    List<Long> ids = new ArrayList<>(typedTuples.size());
    long minTime = 0; // 2
    int os = 1; // 2
    for (ZSetOperations.TypedTuple<String> tuple : typedTuples) { // 5 4 4 2 2
      // 4.1.获取id
      ids.add(Long.valueOf(tuple.getValue()));
      // 4.2.获取分数(时间戳）
      long time = tuple.getScore().longValue();
      if (time == minTime) {
        os++;
      } else {
        minTime = time;
        os = 1;
      }
    }

    // 5.根据id查询blog
    String idStr = StrUtil.join(",", ids);
    List<Blog> blogs = query().in("id", ids).last("ORDER BY FIELD(id," + idStr + ")").list();

    enrich(blogs);
    // 6.封装并返回
    ScrollResult r = new ScrollResult();
    r.setList(blogs);
    r.setOffset(minTime == max ? offset + os : os);
    r.setMinTime(minTime);

    return Result.ok(r);
  }

  private void enrich(List<Blog> blogs) {
    if (blogs.isEmpty()) {
      return;
    }
    List<Long> authorIds =
        blogs.stream().map(Blog::getUserId).distinct().collect(Collectors.toList());
    Map<Long, User> authors =
        userService.listByIds(authorIds).stream().collect(Collectors.toMap(User::getId, u -> u));
    Set<Long> likedIds = new HashSet<>();
    if (UserHolder.getUser() != null) {
      likedIds.addAll(
          baseMapper.selectLikedBlogIds(
              UserHolder.getUser().getId(),
              blogs.stream().map(Blog::getId).collect(Collectors.toList())));
    }
    for (Blog blog : blogs) {
      User author = authors.get(blog.getUserId());
      if (author != null) {
        blog.setName(author.getNickName());
        blog.setIcon(author.getIcon());
      }
      blog.setIsLike(likedIds.contains(blog.getId()));
    }
  }

  private void queryBlogUser(Blog blog) {
    User user = userService.getById(blog.getUserId());
    if (user != null) {
      blog.setName(user.getNickName());
      blog.setIcon(user.getIcon());
    }
  }

  @Override
  public Result queryMyBlog(Integer current) {
    // 获取登录用户
    UserDTO user = UserHolder.getUser();
    // 根据用户查询
    Page<Blog> page =
        query()
            .eq("user_id", user.getId())
            .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
    // 获取当前页数据
    List<Blog> records = page.getRecords();
    enrich(records);
    return Result.ok(records);
  }

  @Override
  public Result queryBlogByShop(Long shopId, Integer current) {
    if (shopId == null || shopId <= 0 || current < 1 || current > 100000) {
      return Result.fail("shopId 和 current 必须是正整数");
    }
    Page<Blog> page =
        query().eq("shop_id", shopId).orderByDesc("create_time").page(new Page<>(current, 5));
    List<Blog> records = page.getRecords();
    enrich(records);
    return Result.ok(records, page.getTotal());
  }

  @Override
  public Result searchBlogEvidence(Long shopId, String keyword, Integer current) {
    if (shopId == null
        || shopId <= 0
        || current == null
        || current < 1
        || current > 100000
        || keyword == null
        || keyword.trim().length() < 2
        || keyword.trim().length() > 40) {
      return Result.fail("shopId、keyword 或 current 不合法");
    }
    String query = keyword.trim();
    Page<Blog> page =
        page(
            new Page<>(current, 5),
            new QueryWrapper<Blog>()
                .eq("shop_id", shopId)
                .and(w -> w.like("title", query).or().like("content", query))
                .orderByDesc("create_time")
                .orderByDesc("id"));
    List<Blog> records = page.getRecords();
    enrich(records);
    return Result.ok(records, page.getTotal());
  }

  @Override
  public Result queryBlogByUserId(Integer current, Long id) {
    // 根据用户查询
    Page<Blog> page =
        query().eq("user_id", id).page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
    // 获取当前页数据
    List<Blog> records = page.getRecords();
    enrich(records);
    return Result.ok(records);
  }
}
