package com.citylens.service.impl;

import com.citylens.analytics.BehaviorEvent;
import com.citylens.analytics.KafkaBehaviorTransport;
import com.citylens.entity.BusinessOutboxTask;
import com.citylens.mapper.BehaviorMapper;
import com.citylens.mapper.VoucherOrderMapper;
import com.citylens.messaging.DeliveryRetryPolicy;
import com.citylens.reliability.MySqlDeadlockRetry;
import com.citylens.service.IBehaviorJournalService;
import com.citylens.utils.FailureMessages;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class BehaviorJournalServiceImpl implements IBehaviorJournalService {
  private static final int CLAIM_BATCH = 10;

  // Boot 4 采用 Jakarta 的 @Resource 注入两个 Mapper，保留按字段名称解析 Bean 的行为。
  // 订单快照查询和分析 Outbox 写入需要在同一个业务事务中使用这两个 Mapper。
  @Resource
  private BehaviorMapper behaviorMapper;

  @Resource
  private VoucherOrderMapper voucherOrderMapper;

  // 改用 Boot 4 提供的 Jackson 3 ObjectMapper，让存入 Outbox 和重试读取时使用相同的
  // JSON 映射规则。既有 payload 仍按 BehaviorEvent 读取，沿用来源订单事件号做幂等判断。
  private final ObjectMapper json;
  private final TransactionTemplate transactions;
  private final ObjectProvider<KafkaBehaviorTransport> transport;
  private final AtomicLong pending = new AtomicLong();
  private final AtomicLong review = new AtomicLong();

  @Value("${citylens.analytics.enabled:false}")
  private boolean enabled;

  public BehaviorJournalServiceImpl(
      ObjectMapper json,
      TransactionTemplate transactions,
      ObjectProvider<KafkaBehaviorTransport> transport) {
    this.json = json;
    this.transactions = transactions;
    this.transport = transport;
  }

  @Autowired
  public void bindMetrics(MeterRegistry registry) {
    registry.gauge("citylens.analytics.outbox.pending", pending);
    registry.gauge("citylens.analytics.outbox.review", review);
  }

  /**
   * 从持久订单快照生成分析事件，在当前业务事务内写入分析 Outbox。
   *
   * <p>事件号沿用来源任务 ID，重放不会生成新的业务身份；当前券的价格或归属不替代历史快照。
   */
  @Override
  public void appendOrderBehaviorEvent(BusinessOutboxTask source) {
    if (!enabled) {
      return;
    }
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("订单分析事件需要业务事务");
    }
    List<Map<String, Object>> rows =
        voucherOrderMapper.selectBehaviorSnapshot(source.getAggregateId());
    if (rows.isEmpty() || rows.get(0).get("shop_id_snapshot") == null) {
      return;
    }
    Map<String, Object> order = rows.get(0);
    // 以建单时的券类型快照区分普通券与秒杀券，后续编辑商品不会改变已发生事件的来源。
    boolean seckill =
        order.get("voucher_type_snapshot") instanceof Number type && type.intValue() == 1;
    BehaviorEvent event =
        BehaviorEvent.current(
            "order:" + source.getId(),
            ((Number) order.get("shop_id_snapshot")).longValue(),
            ((Number) order.get("user_id")).longValue(),
            "ORDER_PAID".equals(source.getKind()) ? "PAID" : "ORDER",
            source.getCreatedAt().getTime(),
            seckill ? "SECKILL" : "ORDINARY",
            source.getAggregateId(),
            null);
    // Jackson 3 的编码方法抛出 tools.jackson.core.JacksonException，替代旧版的
    // JsonProcessingException。只包装编码异常并向外抛出，使当前事务回滚，数据库错误保留原因。
    try {
      behaviorMapper.insertOutboxEvent(
          event.getEventId(), event.getShopId(), json.writeValueAsString(event));
    } catch (JacksonException bad) {
      throw new IllegalArgumentException("订单分析事件编码失败", bad);
    }
  }

  @Override
  public void recordShopVisit(long shopId, Long userId) {
    submitShopVisitEvent(shopId, userId);
  }

  @Override
  public void recordShopVisit(long shopId, Long userId, String visitorId) {
    submitShopVisitEvent(shopId, userId, visitorId);
  }

  /**
   * 提交一条访问统计事件并返回事件号，用于后续查询落库结果。
   *
   * <p>访问事件走尽力投递；返回事件号只表示发起采集，不保证 Kafka 已确认或数据库已落库。
   *
   * <p>分析功能未开启时返回 null。
   */
  @Override
  public String submitShopVisitEvent(long shopId, Long userId) {
    // 兼容原有采集入口。缺少访客标识时仍记录访问次数，不把随机事件编号误当作独立访客。
    return submitShopVisitEvent(shopId, userId, null);
  }

  @Override
  public String submitShopVisitEvent(long shopId, Long userId, String visitorId) {
    if (enabled) {
      String eventId = UUID.randomUUID().toString();
      transport
          .getObject()
          .publishVisitBestEffort(
              BehaviorEvent.current(
                  eventId,
                  shopId,
                  userId,
                  "VISIT",
                  System.currentTimeMillis(),
                  "SHOP",
                  shopId,
                  // 采集边界再次排除双重身份，避免内部调用误将浏览器标识与登录用户关联。
                  userId == null ? visitorId : null));
      return eventId;
    }
    return null;
  }

  @Scheduled(fixedDelayString = "${citylens.reliability.relay-delay-ms:100}")
  /**
   * 领取并发送一批持久分析事件，网络发送在认领事务提交后进行。
   *
   * <p>只有 Kafka 确认后才写 SENT；确认丢失时沿用原事件号重试，由消费端幂等去重。
   */
  @Override
  public void relayAnalyticsOutboxBatch() {
    if (!enabled) {
      return;
    }
    // 普通读只给出候选。认领事务重新核实到期条件和所有权，提交后才允许调用 Kafka。
    List<String> candidates = behaviorMapper.selectClaimableEvents(2 * CLAIM_BATCH);
    if (candidates.isEmpty()) {
      return;
    }
    String owner = UUID.randomUUID().toString();
    List<Map<String, Object>> rows =
        MySqlDeadlockRetry.execute(transactions, tx -> claimNextBatch(candidates, owner));
    for (Map<String, Object> row : rows) {
      try {
        if (behaviorMapper.renewLease((String) row.get("event_id"), owner) == 0) {
          continue;
        }
        transport
            .getObject()
            .publishAndAwaitAcknowledgement(
                json.readValue(row.get("payload").toString(), BehaviorEvent.class));
        behaviorMapper.markSent((String) row.get("event_id"), owner);
      } catch (Exception failure) {
        int attempts = ((Number) row.get("attempts")).intValue() + 1;
        behaviorMapper.recordSendFailure(
            attempts >= DeliveryRetryPolicy.MAX_SEND_ATTEMPTS ? "REVIEW" : "PENDING",
            attempts,
            FailureMessages.summarize(failure),
            DeliveryRetryPolicy.delaySeconds(attempts),
            (String) row.get("event_id"),
            owner);
      }
    }
  }

  private List<Map<String, Object>> claimNextBatch(List<String> candidates, String owner) {
    // 按创建时间排序可能先锁后排序。每次只交给数据库一批主键，首批全忙才尝试下一批。
    for (int start = 0; start < candidates.size(); start += CLAIM_BATCH) {
      List<String> page =
          candidates.subList(start, Math.min(start + CLAIM_BATCH, candidates.size()));
      List<Map<String, Object>> rows = behaviorMapper.lockClaimableEvents(page);
      if (rows.isEmpty()) {
        continue;
      }
      List<String> ids = rows.stream().map(row -> (String) row.get("event_id")).toList();
      if (behaviorMapper.claimEvents(owner, ids) != ids.size()) {
        throw new IllegalStateException("分析事件认领数量与已锁定记录不符");
      }
      return rows;
    }
    return List.of();
  }

  @Scheduled(fixedDelay = 60000)
  @Override
  public void redriveMissingAnalyticsEvents() {
    if (!enabled) {
      return;
    }
    List<String> candidates = behaviorMapper.selectMissingEvents();
    if (!candidates.isEmpty()) {
      MySqlDeadlockRetry.execute(
          transactions,
          tx -> {
            List<String> ids = behaviorMapper.lockMissingEvents(candidates);
            return ids.isEmpty() ? 0 : behaviorMapper.redriveMissingEvents(ids);
          });
    }
  }

  @Scheduled(fixedDelay = 10000)
  @Override
  public void refreshMetrics() {
    if (!enabled) {
      return;
    }
    pending.set(behaviorMapper.countPendingEvents());
    review.set(behaviorMapper.countReviewEvents());
  }
}
