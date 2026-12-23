package com.citylens.service.impl;

import com.citylens.entity.BusinessOutboxTask;
import com.citylens.enums.OutboxState;
import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.mapper.SeckillReservationMapper;
import com.citylens.messaging.BusinessEvent;
import com.citylens.messaging.DeliveryRetryPolicy;
import com.citylens.messaging.EventPublisher;
import com.citylens.reliability.MySqlDeadlockRetry;
import com.citylens.service.IBusinessEventService;
import com.citylens.service.IOutboxRelayService;
import com.citylens.utils.FailureMessages;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

// Boot 4 使用 jakarta.annotation.Resource 注入 BusinessOutboxMapper，保留原有按名称优先的装配规则。
@Slf4j
@Service
public class OutboxRelayServiceImpl implements IOutboxRelayService {

  @Resource
  private BusinessOutboxMapper businessOutboxMapper;

  @Resource
  private SeckillReservationMapper seckillReservationMapper;

  private final TransactionTemplate transactions;
  private final ObjectProvider<EventPublisher> publishers;
  private final IBusinessEventService consumer;
  private final MeterRegistry metrics;
  private final AtomicLong pending = new AtomicLong();
  private final AtomicLong review = new AtomicLong();
  private final AtomicLong inflight = new AtomicLong();

  @Value("${citylens.mq.enabled:false}")
  private boolean mqEnabled;

  @Value("${citylens.mq.lease-seconds:60}")
  private int leaseSeconds;

  @Value("${citylens.mq.relay-batch-size:20}")
  private int batchSize;

  @Value("${citylens.mq.redelivery-seconds:300}")
  private int redeliverySeconds;

  public OutboxRelayServiceImpl(
      TransactionTemplate transactions,
      ObjectProvider<EventPublisher> publishers,
      IBusinessEventService consumer,
      MeterRegistry metrics) {
    this.transactions = transactions;
    this.publishers = publishers;
    this.consumer = consumer;
    this.metrics = metrics;
    metrics.gauge("citylens.outbox.pending", pending);
    metrics.gauge("citylens.outbox.review", review);
    metrics.gauge("citylens.outbox.inflight", inflight);
  }

  /**
   * 用短事务领取一批可投递任务，写入租约后提交。
   *
   * <p>SKIP LOCKED 允许其他 worker 领取不同任务；网络投递放在提交之后，避免长时间持有行锁。
   */
  @Override
  public List<BusinessOutboxTask> claimOutboxBatch(String leaseOwner) {
    return transactions.execute(
        tx -> {
          List<BusinessOutboxTask> tasks =
              businessOutboxMapper.selectClaimableEvents(Math.max(1, Math.min(100, batchSize)));
          for (BusinessOutboxTask task : tasks) {
            businessOutboxMapper.claimEvent(leaseOwner, effectiveLeaseSeconds(), task.getId());
          }
          return tasks;
        });
  }

  /**
   * 领取并投递一批 Outbox 任务，不保证一次清空所有待处理任务。
   *
   * <p>每批使用独立租约 owner，过期或重叠执行时通过 owner 条件避免覆盖新 worker 的结果。
   */
  @Override
  public void relayOutboxBatch() {
    // 批次独立 owner 防止同进程重叠调用在租约过期后互相覆盖。
    String leaseOwner = UUID.randomUUID().toString();
    for (BusinessOutboxTask task : claimOutboxBatch(leaseOwner)) {
      sendClaimedTask(task, leaseOwner);
    }
  }

  private void sendClaimedTask(BusinessOutboxTask task, String leaseOwner) {
    long started = System.nanoTime();
    try {
      if (businessOutboxMapper.renewLease(effectiveLeaseSeconds(), task.getId(), leaseOwner) == 0) {
        return;
      }
      if (deliverOutboxTask(task, leaseOwner)) {
        metrics.counter("citylens.mq.sends", "result", "success").increment();
      }
    } catch (RuntimeException failure) {
      recordSendFailure(task, leaseOwner, failure);
      metrics.counter("citylens.mq.sends", "result", "retry").increment();
      log.warn("事件 {} 投递失败，将按原事件号重试: {}", task.getId(), FailureMessages.summarize(failure));
    } finally {
      metrics.timer("citylens.mq.send").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }
  }

  private boolean deliverOutboxTask(BusinessOutboxTask task, String leaseOwner) {
    BusinessEvent event = BusinessEvent.from(task);
    if (mqEnabled) {
      publishers.getObject().publish(event);
      // 快速消费可能已经完成；owner/state 条件防止 DONE 被覆盖成 SENT。
      businessOutboxMapper.markSent(task.getId(), leaseOwner);
      return true;
    }
    if (event.getDeliverAt() != null && event.getDeliverAt() > System.currentTimeMillis()) {
      businessOutboxMapper.deferDeadline(task.getId(), leaseOwner);
      return false;
    }
    consumer.consume(event, BusinessEventServiceImpl.resolveConsumerGroup(event.getKind()));
    return true;
  }

  private void recordSendFailure(
      BusinessOutboxTask task, String leaseOwner, RuntimeException failure) {
    int attempts = task.getAttempts() + 1;
    boolean needsReview = attempts >= DeliveryRetryPolicy.MAX_SEND_ATTEMPTS;
    String reason = FailureMessages.summarize(failure);
    transactions.execute(
        tx -> {
          int changed =
              businessOutboxMapper.recordSendFailure(
                  attempts,
                  DeliveryRetryPolicy.delaySeconds(attempts),
                  needsReview ? OutboxState.REVIEW.name() : OutboxState.PENDING.name(),
                  reason,
                  task.getId(),
                  leaseOwner);
          if (changed > 0 && needsReview && "SECKILL_FULFILL".equals(task.getKind())) {
            seckillReservationMapper.markProcessingForReview(reason, task.getAggregateId());
          }
          return null;
        });
  }

  private int effectiveLeaseSeconds() {
    return Math.max(10, leaseSeconds);
  }

  /**
   * 重新排队已发送但超过观察窗口仍未消费的事件，沿用原事件号。
   *
   * <p>未来才到期的关单事件暂不重投；重投后的重复消费由 Inbox 与业务幂等规则处理。
   */
  @Scheduled(fixedDelay = 60000)
  @Override
  public void redriveUnconsumedEvents() {
    int age = Math.max(30, redeliverySeconds);
    List<Long> candidates = businessOutboxMapper.selectRedriveCandidates(age);
    if (candidates.isEmpty()) {
      return;
    }
    MySqlDeadlockRetry.execute(
        transactions,
        tx -> {
          // 与消费方一样先锁主键，繁忙的记录留到下一轮。只有仍满足观察窗口的记录才可补投。
          List<Long> locked = businessOutboxMapper.lockRedriveCandidates(candidates);
          if (!locked.isEmpty()) {
            businessOutboxMapper.redriveUnconsumedEvents(locked, age);
          }
          return null;
        });
  }

  @Scheduled(fixedDelay = 10000)
  @Override
  public void refreshMetrics() {
    pending.set(businessOutboxMapper.countPendingEvents());
    review.set(businessOutboxMapper.countReviewEvents());
    inflight.set(businessOutboxMapper.countDueSentEvents());
  }
}
