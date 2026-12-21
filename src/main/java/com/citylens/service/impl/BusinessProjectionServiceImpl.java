package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.entity.BusinessOutboxTask;
import com.citylens.entity.SeckillReservation;
import com.citylens.enums.ReservationState;
import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.mapper.FollowMapper;
import com.citylens.mapper.MediaMapper;
import com.citylens.mapper.SeckillReservationMapper;
import com.citylens.mapper.SocialRevisionMapper;
import com.citylens.mapper.VoucherOrderMapper;
import com.citylens.messaging.BusinessEventType;
import com.citylens.messaging.ProjectionResult;
import com.citylens.reliability.MediaStorage;
import com.citylens.reliability.RedisScripts;
import com.citylens.service.IBehaviorJournalService;
import com.citylens.service.IBusinessProjectionService;
import com.citylens.service.IOrderLifecycleService;
import com.citylens.service.ISeckillService;
import com.citylens.utils.CacheClient;
import jakarta.annotation.Resource;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

// 读关系与读版本必须来自同一时刻，避免把旧状态标记为新版本。
/** 按业务类型分发投影；各步骤读取当前事实，支持消息重放。 */
@Service
public class BusinessProjectionServiceImpl implements IBusinessProjectionService {
  private static final int FEED_BATCH_SIZE = 200;
  private static final int FEED_MAX_ENTRIES = 1000;

  @Resource
  private SocialRevisionMapper revisions;
  private static final DefaultRedisScript<Long> PROJECT =
      RedisScripts.number("social-projection.lua");

  @Resource
  private BusinessOutboxMapper businessOutboxMapper;

  @Resource
  private FollowMapper followMapper;

  @Resource
  private MediaMapper mediaMapper;

  @Resource
  private SeckillReservationMapper seckillReservationMapper;

  @Resource
  private VoucherOrderMapper voucherOrderMapper;

  @Resource
  private ISeckillService coordinator;

  @Resource
  private MediaStorage mediaStorage;

  @Resource
  private ObjectProvider<IOrderLifecycleService> lifecycle;

  @Resource
  private IBehaviorJournalService behavior;

  @Resource
  private RedissonClient redisson;

  private final StringRedisTemplate redis;
  private final CacheClient cache;

  public BusinessProjectionServiceImpl(StringRedisTemplate redis, CacheClient cache) {
    this.redis = redis;
    this.cache = cache;
  }

  @Override
  public ProjectionResult project(BusinessOutboxTask task) {
    BusinessEventType type = BusinessEventType.from(task.getKind());
    if (type != BusinessEventType.LIKE && type != BusinessEventType.FOLLOW) {
      return apply(task, type);
    }
    RLock lock =
        redisson.getLock(
            "lock:projection:"
                + task.getKind()
                + ":"
                + task.getUserId()
                + ":"
                + task.getAggregateId());
    if (!lock.tryLock()) {
      throw new IllegalStateException("关系投影正在处理，稍后重试");
    }
    try {
      return apply(task, type);
    } finally {
      lock.unlock();
    }
  }

  private ProjectionResult apply(BusinessOutboxTask task, BusinessEventType type) {
    switch (type) {
      case ORDER_EXPIRE:
        lifecycle.getObject().closeExpiredOrdinaryOrder(task.getAggregateId());
        break;
      case SECKILL_FULFILL:
        coordinator.fulfillReservationFromMessage(task.getAggregateId());
        break;
      case ORDER_CREATED:
      case ORDER_PAID:
      case ORDER_CLOSED:
        projectOrderEvent(task, type);
        break;
      case MEDIA_DELETE:
        deleteOwnedMedia(task);
        break;
      case SECKILL_PUBLISH:
        publishSeckillActivity(task.getAggregateId());
        break;
      case SECKILL_RETRY:
        enqueueSeckillRetry(task.getAggregateId());
        break;
      case VOUCHER_LIST_INVALIDATE:
        // 聚合 ID 是店铺 ID。通过版本失效同时挡住旧请求回填，重复投递不会修改券库存。
        cache.invalidate("cache:voucher-list:" + task.getAggregateId());
        break;
      case SHOP_GEO_INVALIDATE:
        // 延迟或重复的事件只使分类索引失效，不会用旧坐标覆盖最新位置。
        cache.invalidateShopGeo(task.getAggregateId());
        break;
      case SHOP_INVALIDATE:
        cache.invalidate("cache:shop:" + task.getAggregateId());
        break;
      case FEED:
        return projectFeedBatch(task);
      case FOLLOW:
      case LIKE:
        projectRelation(task.getKind(), task.getUserId(), task.getAggregateId());
        break;
      default:
        throw new IllegalArgumentException("未知 Outbox 类型");
    }
    return ProjectionResult.COMPLETE;
  }

  private void projectOrderEvent(BusinessOutboxTask task, BusinessEventType type) {
    voucherOrderMapper.insertEventHistory(
        task.getId(), task.getAggregateId(), task.getKind(), task.getCreatedAt());
    if (type == BusinessEventType.ORDER_CREATED || type == BusinessEventType.ORDER_PAID) {
      behavior.appendOrderBehaviorEvent(task);
    }
  }

  private void deleteOwnedMedia(BusinessOutboxTask task) {
    String path = MediaStorage.normalize(task.getResourcePath());
    List<String> states = mediaMapper.selectOwnedStates(path, task.getUserId());
    if (states.isEmpty() || "DELETED".equals(states.get(0))) {
      return;
    }
    if (!"DELETING".equals(states.get(0))) {
      throw new IllegalStateException("图片未申请删除，拒绝删除文件");
    }
    // 文件不参与 MySQL 事务；重复删除必须安全，随后登记持久完成状态。
    mediaStorage.delete(path);
    mediaMapper.markDeleted(path);
  }

  private void publishSeckillActivity(long voucherId) {
    Result result = coordinator.publishActivity(voucherId);
    if (!Boolean.TRUE.equals(result.getSuccess())) {
      throw new IllegalStateException(result.getErrorMsg());
    }
  }

  private void enqueueSeckillRetry(long orderId) {
    SeckillReservation reservation = seckillReservationMapper.selectReservation(orderId);
    if (reservation == null) {
      throw new IllegalStateException("抢购请求不存在");
    }
    if (!ReservationState.PROCESSING.matches(reservation.getState())) {
      return;
    }
    Map<String, String> message = new HashMap<>();
    message.put("id", String.valueOf(orderId));
    message.put("userId", reservation.getUserId().toString());
    message.put("voucherId", reservation.getVoucherId().toString());
    redis.opsForStream().add(ISeckillService.STREAM, message);
  }

  private ProjectionResult projectFeedBatch(BusinessOutboxTask task) {
    long cursor = task.getCursorId();
    long blogId = task.getAggregateId();
    double publishedAtMillis = task.getCreatedAt().getTime();
    List<Map<String, Object>> followers =
        followMapper.selectFanBatch(task.getUserId(), cursor, task.getCreatedAt());
    for (Map<String, Object> follower : followers) {
      String feedKey = "feed:" + follower.get("user_id");
      redis.opsForZSet().add(feedKey, String.valueOf(blogId), publishedAtMillis);
      redis.opsForZSet().removeRange(feedKey, 0, -FEED_MAX_ENTRIES - 1);
      cursor = ((Number) follower.get("id")).longValue();
    }
    businessOutboxMapper.updateCursor(cursor, task.getId());
    return followers.size() < FEED_BATCH_SIZE
        ? ProjectionResult.COMPLETE
        : ProjectionResult.CONTINUE;
  }

  private void projectRelation(String kind, long userId, long target) {
    // 事件只告诉我们哪条关系可能改变。重读当前事实，防止旧的“取消”事件覆盖后续再次点赞。
    Map<String, Object> current = revisions.snapshot(kind, userId, target);
    boolean like = "LIKE".equals(kind);
    long owner = like ? target : userId;
    String key = (like ? "blog:liked:" : "follows:") + owner;
    String versions = "social:version:" + kind + ":" + owner;
    // 点赞排行按原始点赞时间打分。重复投递不会改变排名，取消时在同一脚本内删除成员并保留版本。
    Long result =
        redis.execute(
            PROJECT,
            List.of(key, versions),
            Long.toString(like ? userId : target),
            current.get("revision").toString(),
            current.get("present").toString(),
            current.get("score").toString(),
            kind);
    if (result == null) {
      throw new IllegalStateException("关系投影未确认");
    }
  }
}
