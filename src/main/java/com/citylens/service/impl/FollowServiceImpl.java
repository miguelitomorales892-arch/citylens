package com.citylens.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Follow;
import com.citylens.mapper.FollowMapper;
import com.citylens.mapper.SocialRevisionMapper;
import com.citylens.service.IActivityService;
import com.citylens.service.IBusinessOutboxService;
import com.citylens.service.IFollowService;
import com.citylens.service.IInboxService;
import com.citylens.service.IUserService;
import com.citylens.utils.UserHolder;
import jakarta.annotation.Resource;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
// Boot 4 使用 jakarta.annotation.Resource 注入 IUserService，保留原有按名称优先的装配规则。
/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {
  @Resource
  private IInboxService inbox;

  @Resource
  private IActivityService activity;

  @Resource
  private IUserService userService;

  @Resource
  private TransactionTemplate transactions;

  @Resource
  private IBusinessOutboxService outbox;

  @Resource
  private SocialRevisionMapper revisions;

  @Override
  public Result follow(Long target, Boolean enabled) {
    long user = UserHolder.getUser().getId();
    if (target == null || target == user || userService.getById(target) == null) {
      return Result.fail("关注对象无效");
    }
    return transactions.execute(
        tx -> {
          int changed =
              Boolean.TRUE.equals(enabled)
                  ? baseMapper.insertEdge(user, target)
                  : baseMapper.deleteEdge(user, target);
          if (changed > 0) {
            // 仅真实变更才推进版本，关系、版本与异步任务一起提交，取消后也保留最后一次版本。
            revisions.advance("FOLLOW", user, target, Boolean.TRUE.equals(enabled));
            // 仅新增关注时通知对方，取消和重复点击不制造新消息。详情指向关注者。
            if (Boolean.TRUE.equals(enabled)) {
              Object revision = revisions.snapshot("FOLLOW", user, target).get("revision");
              // 关注的是作者，全站统计才计入。编号用较短的 36 进制编码，最长仍可装入原事件字段。
              activity.record(
                  "FOLLOW",
                  0,
                  user,
                  target,
                  Long.toString(user, 36) + ":" + Long.toString(target, 36) + ":" + revision);
              inbox.send("FOLLOW", user + ":" + target + ":" + revision, target, user, user, user);
            }
            outbox.appendBusinessEvent("FOLLOW", target, user);
          }
          return Result.ok();
        });
  }

  @Override
  public Result isFollow(Long target) {
    return Result.ok(baseMapper.countEdge(UserHolder.getUser().getId(), target) > 0);
  }

  @Override
  public Result followCommons(Long other) {
    List<Long> ids = baseMapper.selectCommonFollowIds(UserHolder.getUser().getId(), other);
    if (ids.isEmpty()) {
      return Result.ok(Collections.emptyList());
    }
    return Result.ok(
        userService.listByIds(ids).stream()
            .map(u -> BeanUtil.copyProperties(u, UserDTO.class))
            .collect(Collectors.toList()));
  }
}
