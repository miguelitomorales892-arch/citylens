package com.citylens.service.impl;

import cn.hutool.json.JSONUtil;
import com.citylens.dto.Result;
import com.citylens.entity.SeckillPublication;
import com.citylens.entity.SeckillReservation;
import com.citylens.entity.VoucherOrder;
import com.citylens.enums.ReservationState;
import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.mapper.SeckillReservationMapper;
import com.citylens.mapper.SeckillVoucherMapper;
import com.citylens.mapper.StockReleaseMapper;
import com.citylens.mapper.VoucherOrderMapper;
import com.citylens.reliability.RedisScripts;
import com.citylens.service.IActivityService;
import com.citylens.service.IInboxService;
import com.citylens.service.ISeckillService;
import com.citylens.service.IStockReleaseService;
import com.citylens.service.IVoucherOrderService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.ByteRecord;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamInfo;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

// Boot 4 使用 jakarta.annotation.Resource 注入 BusinessOutboxMapper，保留原有按名称优先的装配规则。
// 启动和销毁回调都迁至 Jakarta，确保容器关闭时能释放秒杀消费线程。
@Slf4j
@Service
// 秒杀初始化会读取活动表，必须等待数据库迁移完成。
@DependsOn("flywayInitializer")
public class SeckillServiceImpl implements ISeckillService {
  @Resource
  private IInboxService inbox;

  @Resource
  private IActivityService activity;

  public static final String STREAM = "stream.orders";
  public static final String GROUP = "g1";

  private static final DefaultRedisScript<Long> STREAM_LAG = RedisScripts.number("stream-lag.lua");
  private static final DefaultRedisScript<Long> COMPENSATE =
      RedisScripts.number("seckill-compensate.lua");
  private static final String COMPENSATIONS = "citylens.seckill.compensations";
  private static final String REDIS_CHECKS = "citylens.seckill.redis.checks";

  @Resource
  private BusinessOutboxMapper businessOutboxMapper;

  @Resource
  private SeckillReservationMapper seckillReservationMapper;

  @Resource
  private SeckillVoucherMapper seckillVoucherMapper;

  @Resource
  private VoucherOrderMapper voucherOrderMapper;

  @Resource
  private StockReleaseMapper releases;

  @Resource
  private IStockReleaseService stockRelease;

  private final String consumer = "worker-" + UUID.randomUUID();
  private final StringRedisTemplate redis;
  private final TransactionTemplate transactions;
  private final RedissonClient redisson;
  private final ObjectProvider<IVoucherOrderService> orders;
  private final MeterRegistry metrics;
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "seckill-consumer");
            t.setDaemon(true);
            return t;
          });
  private volatile boolean running;
  private String pendingCursor = "-";
  private final AtomicLong streamLag = new AtomicLong();
  private final AtomicLong reviewSize = new AtomicLong();
  private final AtomicLong pendingSize = new AtomicLong();

  @Value("${citylens.reliability.max-deliveries:5}")
  private int maxDeliveries;

  @Value("${citylens.reliability.claim-idle-ms:30000}")
  private long idleMillis;

  @Value("${citylens.reliability.scheduling-enabled:true}")
  private boolean enabled;

  @Value("${citylens.mq.enabled:false}")
  private boolean mqEnabled;

  @Value("${citylens.mq.seckill-enabled:false}")
  private boolean mqSeckill;

  public SeckillServiceImpl(
      StringRedisTemplate redis,
      TransactionTemplate transactions,
      RedissonClient redisson,
      ObjectProvider<IVoucherOrderService> orders,
      MeterRegistry metrics) {
    this.redis = redis;
    this.transactions = transactions;
    this.redisson = redisson;
    this.orders = orders;
    this.metrics = metrics;
    metrics.gauge("citylens.seckill.pending", pendingSize);
    metrics.gauge("citylens.seckill.lag", streamLag);
    metrics.gauge("citylens.seckill.review", reviewSize);
    // 启动时登记全部固定结果，让首次采集即可区分“计数为零”和“指标未采集”。
    // 只登记固定结果，不把用户、订单和券编号做成标签，具体对象仍通过管理接口核对。
    // 抢券可能在一次抓取间隔内结束。提前登记这些指标，才能记录第一次抢券的增量。
    for (String result :
        List.of(
            "accepted",
            "sold_out",
            "duplicate",
            "inactive",
            "invalid",
            "unavailable",
            "transport_error")) {
      metrics.counter("citylens.seckill.admissions", "result", result);
    }
    for (String result : List.of("success", "failed", "review", "retry", "invalid")) {
      metrics.counter("citylens.seckill.deliveries", "result", result);
    }
    for (String result : List.of("consistent", "difference")) {
      metrics.counter("citylens.seckill.reconciliations", "result", result);
    }
    for (String result : List.of("applied", "noop", "failed")) {
      metrics.counter(COMPENSATIONS, "result", result);
    }
    for (String result : List.of("consistent", "difference", "missing")) {
      metrics.counter(REDIS_CHECKS, "result", result);
    }
  }

  @PostConstruct
  public void start() {
    redis.execute(
        (RedisCallback<Object>)
            connection -> {
              try {
                connection.execute(
                    "XGROUP",
                    bytes("CREATE"),
                    bytes(STREAM),
                    bytes(GROUP),
                    bytes("0"),
                    bytes("MKSTREAM"));
              } catch (RuntimeException e) {
                if (!hasMessage(e, "BUSYGROUP")) {
                  throw e;
                }
              }
              return null;
            });
    // Auto-publish only never-used activities; missing Redis state for a used activity fails
    // closed.
    for (Map<String, Object> row : seckillVoucherMapper.selectPublicationStates()) {
      long id = ((Number) row.get("voucher_id")).longValue();
      if (row.get("has_published") == null) {
        log.warn("活动 {} 缺少持久化发布基线，保持入口关闭并等待人工核对", id);
        continue;
      }
      if ("ACTIVE".equals(redis.opsForHash().get("seckill:activity:" + id, "state"))) {
        seckillVoucherMapper.markPublished(id);
        continue;
      }
      if (((Number) row.get("has_published")).intValue() == 0
          && !Boolean.TRUE.equals(redis.hasKey("seckill:activity:" + id))
          && seckillReservationMapper.countByVoucherId(id) == 0
          && Boolean.TRUE.equals(redis.opsForStream().size(STREAM) == 0)) {
        publishActivity(id);
      }
    }
    if (enabled) {
      running = true;
      executor.submit(this::consumeOrderStreamMessages);
    }
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static boolean hasMessage(Throwable e, String text) {
    while (e != null) {
      if (e.getMessage() != null && e.getMessage().contains(text)) {
        return true;
      }
      e = e.getCause();
    }
    return false;
  }

  @PreDestroy
  public void stop() {
    running = false;
    executor.shutdownNow();
  }

  private void consumeOrderStreamMessages() {
    while (running && !Thread.currentThread().isInterrupted()) {
      try {
        List<MapRecord<String, Object, Object>> records =
            redis
                .opsForStream()
                .read(
                    Consumer.from(GROUP, consumer),
                    StreamReadOptions.empty().count(10).block(Duration.ofSeconds(1)),
                    StreamOffset.create(STREAM, ReadOffset.lastConsumed()));
        if (records != null) {
          for (MapRecord<String, Object, Object> record : records) {
            handleOrderStreamMessage(record);
          }
        }
        // XCLAIM transfers idle entries from any dead/slow consumer, not just this worker's
        // own PEL.
        reclaimPending();
        pendingSize.set(redis.opsForStream().pending(STREAM, GROUP).getTotalPendingMessages());
      } catch (RuntimeException e) {
        if (!running) {
          break;
        }
        log.warn("秒杀消费暂时失败，将重试", e);
        try {
          Thread.sleep(1000);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  @Scheduled(fixedDelay = 10000)
  public void refreshMetrics() {
    pendingSize.set(redis.opsForStream().pending(STREAM, GROUP).getTotalPendingMessages());
    Long lag = redis.execute(STREAM_LAG, Collections.singletonList(STREAM), GROUP);
    streamLag.set(lag == null ? -1 : lag);
    reviewSize.set(seckillReservationMapper.countReviewRequests());
  }

  private void reclaimPending() {
    Range<String> range =
        "-".equals(pendingCursor) ? Range.unbounded() : Range.leftOpen(pendingCursor, "+");
    PendingMessages pending = redis.opsForStream().pending(STREAM, GROUP, range, 50);
    // Rotate even past entries which are not idle yet, so a young first page cannot starve the
    // tail.
    pendingCursor = "-";
    for (PendingMessage message : pending) {
      if (pending.size() == 50) {
        pendingCursor = message.getId().getValue();
      }
      long delay =
          idleMillis * Math.min(16, 1L << Math.min(4, (int) message.getTotalDeliveryCount() - 1));
      if (message.getElapsedTimeSinceLastDelivery().toMillis() < delay) {
        continue;
      }
      for (MapRecord<String, Object, Object> record :
          claim(consumer, Duration.ofMillis(delay), message.getId())) {
        handleOrderStreamMessage(record);
      }
    }
  }

  List<MapRecord<String, Object, Object>> claim(String worker, Duration idle, RecordId id) {
    List<ByteRecord> bytes =
        redis.execute(
            (RedisCallback<List<ByteRecord>>)
                connection ->
                    connection.streamCommands().xClaim(bytes(STREAM), GROUP, worker, idle, id));
    List<MapRecord<String, Object, Object>> records = new ArrayList<>();
    if (bytes != null) {
      for (ByteRecord record : bytes) {
        Map<Object, Object> values = new LinkedHashMap<>();
        record
            .getValue()
            .forEach(
                (key, value) ->
                    values.put(
                        new String(key, StandardCharsets.UTF_8),
                        new String(value, StandardCharsets.UTF_8)));
        records.add(MapRecord.create(STREAM, values).withId(record.getId()));
      }
    }
    return records;
  }

  private void handleOrderStreamMessage(MapRecord<String, Object, Object> record) {
    VoucherOrder order = null;
    boolean reservationMatched = false;
    long began = System.nanoTime();
    try {
      Map<Object, Object> value = record.getValue();
      order =
          new VoucherOrder()
              .setId(parsePositiveLongField(value, "id"))
              .setUserId(parsePositiveLongField(value, "userId"))
              .setVoucherId(parsePositiveLongField(value, "voucherId"));
      registerAndValidateReservation(order);
      reservationMatched = true;
      if (ReservationState.PROCESSING.matches(queryReservationState(order.getId()))) {
        if (mqEnabled && mqSeckill) {
          enqueueFulfillmentTask(order);
          // The durable outbox owns delivery now. Preserve the Lua PROCESSING display
          // state.
          redis.opsForStream().acknowledge(STREAM, GROUP, record.getId());
          return;
        } else {
          orders.getObject().persistSeckill(order);
        }
      }
      // Database commit precedes cache update and ACK. Duplicate delivery can safely repair
      // either.
      syncReservationStateAndAcknowledgeMessage(record, order.getId());
    } catch (InvalidOrderMessage e) {
      // A conflicting payload is isolated by message ID. It has no authority over the real
      // reservation.
      quarantine(record, order, e);
    } catch (RuntimeException e) {
      metrics.counter("citylens.seckill.deliveries", "result", "retry").increment();
      if (reservationMatched) {
        seckillReservationMapper.recordAttempt(summarizeFailureReason(e), order.getId());
        SeckillReservation reservation = seckillReservationMapper.selectAttemptState(order.getId());
        if (reservation != null) {
          String state = reservation.getState();
          if (!ReservationState.PROCESSING.matches(state)) {
            syncReservationStateAndAcknowledgeMessage(record, order.getId());
          } else if (reservation.getAttempts() >= maxDeliveries) {
            final long id = order.getId();
            transactions.execute(
                status -> {
                  seckillReservationMapper.selectStateForUpdate(id);
                  if (seckillReservationMapper.markProcessingForReview(
                          summarizeFailureReason(e), id)
                      > 0) {
                    saveDeadLetter(record, id, e);
                  }
                  return null;
                });
            // Re-read after commit: another consumer may already have completed the
            // order.
            syncReservationStateAndAcknowledgeMessage(record, id);
          }
        }
      }
      // Registration/connection errors leave the message pending, without inventing a
      // business failure.
      log.warn("订单消息 {} 执行失败: {}", record.getId(), summarizeFailureReason(e));
    } finally {
      metrics
          .timer("citylens.seckill.consume")
          .record(System.nanoTime() - began, TimeUnit.NANOSECONDS);
    }
  }

  /**
   * 把持久预约状态同步到 Redis 展示层，再确认当前 Stream 消息。
   *
   * <p>ACK 表示此消息不再重试，状态可能是 SUCCESS、FAILED 或 REVIEW，并不等同于订单成功。
   *
   * <p>展示状态写入失败时不 ACK，后续投递可以按数据库的当前状态修复展示。
   */
  private void syncReservationStateAndAcknowledgeMessage(
      MapRecord<String, Object, Object> record, long orderId) {
    String state = queryReservationState(orderId);
    redis.opsForHash().put("seckill:request:" + orderId, "state", state);
    redis.opsForStream().acknowledge(STREAM, GROUP, record.getId());
    metrics
        .counter("citylens.seckill.deliveries", "result", state.toLowerCase(Locale.ROOT))
        .increment();
  }

  private void quarantine(
      MapRecord<String, Object, Object> record, VoucherOrder order, RuntimeException e) {
    transactions.execute(
        status -> {
          saveDeadLetter(record, order == null ? null : order.getId(), e);
          return null;
        });
    redis.opsForStream().acknowledge(STREAM, GROUP, record.getId());
    metrics.counter("citylens.seckill.deliveries", "result", "invalid").increment();
    log.warn("隔离冲突或无效消息 {}: {}", record.getId(), summarizeFailureReason(e));
  }

  private void saveDeadLetter(
      MapRecord<String, Object, Object> record, Long orderId, RuntimeException e) {
    seckillReservationMapper.insertDeadLetter(
        record.getId().getValue(),
        orderId,
        JSONUtil.toJsonStr(record.getValue()),
        summarizeFailureReason(e));
  }

  private static class InvalidOrderMessage extends RuntimeException {
    InvalidOrderMessage(String message) {
      super(message);
    }
  }

  private static long parsePositiveLongField(Map<Object, Object> fields, String fieldName) {
    Object raw = fields.get(fieldName);
    if (raw == null) {
      throw new InvalidOrderMessage("消息缺少 " + fieldName);
    }
    try {
      long parsed = Long.parseLong(raw.toString());
      if (parsed <= 0) {
        throw new InvalidOrderMessage("消息参数无效");
      }
      return parsed;
    } catch (NumberFormatException e) {
      throw new InvalidOrderMessage("消息参数无效: " + fieldName);
    }
  }

  private static String summarizeFailureReason(Throwable e) {
    String text = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    return text.substring(0, Math.min(500, text.length()));
  }

  /**
   * 在事务中登记持久履约任务，把后续投递交给 Outbox。
   *
   * <p>调用者必须等事务提交成功后再 ACK Stream；否则进程崩溃会丢掉尚未持久化的工作。
   */
  private void enqueueFulfillmentTask(VoucherOrder order) {
    transactions.execute(
        tx -> {
          businessOutboxMapper.insertSeckillFulfillment(
              order.getId(), order.getUserId(), "seckill:" + order.getId());
          // An explicit reservation retry can re-publish the same quarantined event.
          businessOutboxMapper.retryFulfillment("seckill:" + order.getId());
          return null;
        });
    metrics.counter("citylens.seckill.handoffs", "result", "durable").increment();
  }

  /**
   * 按持久抢购资格处理履约事件，重复的终态事件不再次扣库存。
   *
   * <p>Redis 展示更新放在事务提交之后；展示故障不能把已经落库的订单回滚或改成失败。
   */
  @Override
  public void fulfillReservationFromMessage(long orderId) {
    SeckillReservation reservation = seckillReservationMapper.selectFulfillment(orderId);
    if (reservation == null) {
      throw new IllegalStateException("缺少持久化抢购资格");
    }
    String state = reservation.getState();
    if (ReservationState.SUCCESS.matches(state) || ReservationState.FAILED.matches(state)) {
      return;
    }
    if (!ReservationState.PROCESSING.matches(state)) {
      throw new IllegalStateException("秒杀请求等待人工核对");
    }
    VoucherOrder order =
        new VoucherOrder()
            .setId(orderId)
            .setUserId(reservation.getUserId())
            .setVoucherId(reservation.getVoucherId());
    orders.getObject().persistSeckill(order);
    // Database status is authoritative. Redis is a best-effort display projection after commit.
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            try {
              redis
                  .opsForHash()
                  .put("seckill:request:" + orderId, "state", queryReservationState(orderId));
            } catch (RuntimeException unavailable) {
              log.warn("请求 {} 的 Redis 展示状态待修复，数据库履约已提交", orderId);
            }
          }
        });
  }

  /**
   * 登记抢购资格，并核对重复订单号的用户、券是否一致。
   *
   * <p>INSERT IGNORE 只避免重复写入，不能证明消息身份正确；冲突消息必须单独隔离。
   */
  private void registerAndValidateReservation(VoucherOrder order) {
    // 预约登记和抢购事件同事务。建单失败仍保留已受理的事实，但 Stream 重放不再重复统计。
    transactions.executeWithoutResult(status -> registerRequest(order));
  }

  private void registerRequest(VoucherOrder order) {
    int created =
        seckillReservationMapper.insertReservation(
            order.getId(), order.getVoucherId(), order.getUserId());
    SeckillReservation reservation = seckillReservationMapper.selectReservation(order.getId());
    if (reservation == null
        || !reservation.getVoucherId().equals(order.getVoucherId())
        || !reservation.getUserId().equals(order.getUserId())) {
      throw new InvalidOrderMessage("秒杀资格或订单号冲突，需核对");
    }
    if (created == 1) {
      activity.claim(order.getVoucherId(), order.getUserId(), order.getId());
    }
  }

  /**
   * 锁定预约行并判断是否可以继续履约，由订单事务调用。
   *
   * @return true 表示仍在 PROCESSING；false 表示已经成功或失败，不应再次扣库存。 REVIEW 状态抛异常，等待人工处理；false 不是“没有取得锁”。
   */
  @Override
  public boolean lockReservationForFulfillment(VoucherOrder order) {
    // Stream 和队列重放都可以到达这里。只按订单号读状态，无法阻止
    // 错误用户或错误券沿用别人的资格。复用完整预约行锁，在扣库存的同一事务内复核。
    SeckillReservation reservation =
        seckillReservationMapper.selectReservationForUpdate(order.getId());
    if (reservation == null) {
      throw new IllegalStateException("缺少持久化抢购资格");
    }
    if (!reservation.getUserId().equals(order.getUserId())
        || !reservation.getVoucherId().equals(order.getVoucherId())) {
      throw new IllegalStateException("履约订单与抢购资格不一致");
    }
    String state = reservation.getState();
    if (ReservationState.FAILED.matches(state) || ReservationState.SUCCESS.matches(state)) {
      return false;
    }
    if (!ReservationState.PROCESSING.matches(state)) {
      throw new IllegalStateException("订单等待人工核对");
    }
    return true;
  }

  /**
   * 登记持久履约成功，由扣库存、写订单的同一个事务调用。
   *
   * <p>此方法只更新数据库；Redis 展示状态由提交后的流程同步。
   */
  @Override
  public void markReservationSuccessful(long orderId) {
    // 状态更新若没有命中，库存和新订单也必须回滚，否则重试将看到相互矛盾的两份事实。
    if (seckillReservationMapper.markSuccess(orderId) != 1) {
      throw new IllegalStateException("预约状态已改变，取消本次履约");
    }
    // 仅事务提交后的真实建单结果进入收件箱。受理和等待审核的过程状态仍由原状态流展示。
    long buyer = seckillReservationMapper.selectReservationForUpdate(orderId).getUserId();
    inbox.send("SECKILL", "created:" + orderId, buyer, 0, orderId, orderId);
  }

  @Override
  public String queryReservationState(long orderId) {
    return seckillReservationMapper.selectState(orderId);
  }

  @Override
  public Result queryReservationStatus(long orderId, long userId) {
    List<Map<String, Object>> rows = seckillReservationMapper.selectOwnedRequest(orderId, userId);
    if (!rows.isEmpty()) {
      rows.get(0).put("order_id", String.valueOf(orderId));
      return Result.ok(rows.get(0));
    }
    Map<Object, Object> request = redis.opsForHash().entries("seckill:request:" + orderId);
    if (!String.valueOf(userId).equals(request.get("userId"))) {
      return Result.fail("请求不存在");
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("order_id", String.valueOf(orderId));
    result.put("voucher_id", request.get("voucherId"));
    result.put("state", request.get("state"));
    // 预占后消费者可能还没登记预约，版本 0 排在所有持久化快照之前。
    // 浏览器收到较新的状态后，可以安全忽略迟到的 Redis 受理响应。
    result.put("version", 0L);
    return Result.ok(result);
  }

  /** 首次发布活动；已有抢购记录时拒绝重新初始化执行库存。 */
  @Override
  public Result publishActivity(long voucherId) {
    return prepareActivityPublication(voucherId, PublicationMode.INITIAL);
  }

  /** 人工核对后的恢复入口；先确认共享 Stream 和持久预约中没有在途工作。 */
  @Override
  public Result recoverActivity(long voucherId) {
    return prepareActivityPublication(voucherId, PublicationMode.RECOVERY);
  }

  private Result prepareActivityPublication(long voucherId, PublicationMode mode) {
    boolean recovering = mode == PublicationMode.RECOVERY;
    RLock lock = redisson.getLock("lock:publish:" + voucherId);
    if (!lock.tryLock()) {
      return Result.fail("活动正在准备");
    }
    try {
      // 发布锁只能串行化发布和恢复，抢购 Lua 不获取这把锁。此处只校验发布基线，
      // 避免为不存在的活动创建 Redis 键，也避免提前读出的库存被后续抢购消耗。
      Integer published = seckillVoucherMapper.selectPublishedFlag(voucherId);
      if (published == null) {
        return Result.fail("活动不存在或缺少发布基线");
      }
      String activityKey = "seckill:activity:" + voucherId;
      Result admission = checkPublicationAdmission(voucherId, recovering, activityKey, published);
      if (admission != null) {
        return admission;
      }
      // 先暂停入口，再读持久事实和检查在途消息；失败时保持暂停，不能继续售卖。
      redis.opsForHash().put(activityKey, "state", "PREPARING");
      if (recovering && hasUnfinishedActivityWork(voucherId)) {
        return Result.fail("仍有在途或待核对请求，活动保持暂停，请先处理");
      }
      if (!recovering && seckillReservationMapper.countByVoucherId(voucherId) > 0) {
        return Result.fail("已有抢购记录，请走核对恢复流程");
      }
      // 入口已经暂停，且关门前受理的订单都已处理完。这时才读取要写回 Redis 的库存，
      // 防止把最后一张已经落库的券重新放出。数据缺失时保持暂停，等待管理员核对。
      SeckillPublication activity = seckillVoucherMapper.selectPublicationDetails(voucherId);
      if (activity == null) {
        return Result.fail("活动不存在");
      }
      rebuildBuyerIndex(voucherId);
      activatePublication(activity, activityKey);
      return Result.ok();
    } finally {
      lock.unlock();
    }
  }

  /** null 表示可继续准备；非 null 表示已完成或必须拒绝发布。 */
  private Result checkPublicationAdmission(
      long voucherId, boolean recovering, String activityKey, int published) {
    if (recovering) {
      return null;
    }
    if ("ACTIVE".equals(redis.opsForHash().get(activityKey, "state"))) {
      return Result.ok();
    }
    if (published == 1) {
      return Result.fail("已发布活动的执行状态缺失，请先核对并恢复");
    }
    long buyers =
        Optional.ofNullable(redis.opsForSet().size("seckill:order:" + voucherId)).orElse(0L);
    long requests =
        Optional.ofNullable(redis.opsForHash().size("seckill:requests:" + voucherId)).orElse(0L);
    if (buyers > 0 || requests > 0) {
      return Result.fail("已有抢购数据，请走核对恢复流程");
    }
    return null;
  }

  private boolean hasUnfinishedActivityWork(long voucherId) {
    // 按消息流转方向检查。若先查待确认再查未读，消费者恰好在两次查询之间领取消息，
    // 两边就都会显示为空。先查未读，再查待确认，最后查交接到数据库的未完成预约。
    if (hasUnreadStreamMessages()) {
      return true;
    }
    PendingMessages pending = redis.opsForStream().pending(STREAM, GROUP, Range.unbounded(), 1);
    return !pending.isEmpty() || seckillReservationMapper.countUnfinishedRequests(voucherId) > 0;
  }

  private boolean hasUnreadStreamMessages() {
    List<StreamInfo.XInfoGroup> groups =
        redis.opsForStream().groups(STREAM).stream().collect(Collectors.toList());
    // 新版 Stream 与有序集合共用 connection.Limit，读取末尾一条即可核对消费位置。
    List<MapRecord<String, Object, Object>> tail =
        redis.opsForStream().reverseRange(STREAM, Range.unbounded(), Limit.limit().count(1));
    if (tail.isEmpty()) {
      return false;
    }
    String tailId = tail.get(0).getId().getValue();
    return groups.stream()
        .anyMatch(
            group -> GROUP.equals(group.groupName()) && !tailId.equals(group.lastDeliveredId()));
  }

  private void rebuildBuyerIndex(long voucherId) {
    List<Map<String, Object>> buyers = seckillReservationMapper.selectSuccessfulBuyers(voucherId);
    redis.delete(Arrays.asList("seckill:order:" + voucherId, "seckill:requests:" + voucherId));
    for (Map<String, Object> buyer : buyers) {
      String userId = buyer.get("user_id").toString();
      redis.opsForSet().add("seckill:order:" + voucherId, userId);
      redis
          .opsForHash()
          .put("seckill:requests:" + voucherId, userId, buyer.get("order_id").toString());
    }
  }

  private void activatePublication(SeckillPublication activity, String activityKey) {
    redis
        .opsForValue()
        .set("seckill:stock:" + activity.getVoucherId(), activity.getStock().toString());
    Map<String, String> config = new HashMap<>();
    config.put("begin", String.valueOf(activity.getBeginTime().getTime()));
    config.put("end", String.valueOf(activity.getEndTime().getTime()));
    config.put("state", Integer.valueOf(1).equals(activity.getStatus()) ? "ACTIVE" : "PAUSED");
    seckillVoucherMapper.markPublished(activity.getVoucherId());
    redis.opsForHash().putAll(activityKey, config);
    // 恢复时覆盖的是已包含退款、关单返还量的数据库库存，未确认的记录不能再叠加一次。
    releases.rebuilt(activity.getVoucherId());
  }

  /**
   * 将待复核预约恢复为 PROCESSING，并在同一事务中登记重试任务。
   *
   * <p>后续由投影重新进入 Stream，当前调用不直接履约，也不提前确认原消息。
   */
  @Override
  public Result retryReservation(long orderId) {
    return transactions.execute(
        tx -> {
          SeckillReservation reservation =
              seckillReservationMapper.selectReservationForUpdate(orderId);
          if (reservation == null || !ReservationState.REVIEW.matches(reservation.getState())) {
            return Result.fail("请求不在待核对状态");
          }
          seckillReservationMapper.resetForRetry(orderId);
          businessOutboxMapper.insertSeckillRetry(orderId);
          return Result.ok();
        });
  }

  /**
   * 人工确认失败后，保存 FAILED 状态并尝试补偿 Redis 预扣库存。
   *
   * <p>数据库先提交，Redis 随后执行 Lua；两者不属于同一事务，补偿失败会保留已提交的状态。
   *
   * <p>Lua 只释放与当前订单号匹配的购买资格，重复调用不会重复加库存或释放后续订单资格。
   */
  @Override
  public Result markReservationFailedAndCompensateRedis(long orderId) {
    Result<SeckillReservation> result =
        transactions.execute(
            tx -> {
              SeckillReservation reservation =
                  seckillReservationMapper.selectReservationForUpdate(orderId);
              if (reservation == null) {
                return Result.fail("请求不存在");
              }
              if (!ReservationState.FAILED.matches(reservation.getState())
                  && !ReservationState.REVIEW.matches(reservation.getState())) {
                return Result.fail("仅能处理已隔离的失败请求");
              }
              if (voucherOrderMapper.countByOrderId(orderId) > 0) {
                return Result.fail("订单已经落库，不能回补库存");
              }
              seckillReservationMapper.markFailed(orderId);
              // 即便 Redis 补偿稍后重试，已经核实的失败事实也只提醒一次。
              inbox.send(
                  "FAILED", "failed:" + orderId, reservation.getUserId(), 0, orderId, orderId);
              return Result.ok(reservation);
            });
    if (!Boolean.TRUE.equals(result.getSuccess())) {
      return result;
    }
    SeckillReservation reservation = result.getData();
    String voucherIdText = reservation.getVoucherId().toString();
    // 只统计真正进入 Redis 补偿的尝试。前置校验拒绝、关单返还和退款返还不属于这条链路。
    // 默认按未确认处理，脚本异常沿原路径抛出，finally 确保每次调用只计一次。网络异常时应先核对库存，
    // 因为收不到结果也可能是执行完成后响应丢失，不能据此直接再加一张券。
    String outcome = "failed";
    try {
      Long compensationResultCode =
          redis.execute(
              COMPENSATE,
              Arrays.asList(
                  "seckill:stock:" + voucherIdText,
                  "seckill:order:" + voucherIdText,
                  "seckill:requests:" + voucherIdText,
                  "seckill:request:" + orderId),
              reservation.getUserId().toString(),
              String.valueOf(orderId));
      if (compensationResultCode == null || compensationResultCode < 0) {
        return Result.fail("失败状态已保存，Redis 尚未补偿，请重试或核对恢复");
      }
      // Lua 返回 1 才确实回补库存。返回 0 表示原资格已释放或归属已变，不能把重试当作新增库存。
      outcome = compensationResultCode == 1 ? "applied" : "noop";
      return Result.ok();
    } finally {
      metrics.counter(COMPENSATIONS, "result", outcome).increment();
    }
  }

  private Map<String, Object> inventorySnapshot(long voucherId) {
    // 让明细和汇总看到同一时刻的预约与返还记录。使用独立的只读模板，定时巡检自调用也会生效。
    TransactionTemplate read = new TransactionTemplate(transactions.getTransactionManager());
    read.setReadOnly(true);
    read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    return read.execute(
        tx -> {
          List<Map<String, Object>> rows = seckillVoucherMapper.selectInventory(voucherId);
          if (rows.isEmpty()) {
            return null;
          }
          Map<String, Object> snapshot = new LinkedHashMap<>(rows.get(0));
          snapshot.put("release_details", releases.details(voucherId));
          return snapshot;
        });
  }

  /**
   * 读取数据库库存、已落库订单、持久预约和 Redis 库存，生成差异报告。
   *
   * <p>此方法记录观察指标，不覆盖或修复库存；差异还可能包含未登记的在途 Stream 消息。
   */
  @Override
  public Result queryInventoryReconciliationReport(long voucherId) {
    Map<String, Object> snapshot = inventorySnapshot(voucherId);
    if (snapshot == null) {
      return Result.fail("活动不存在");
    }
    long initialStock = ((Number) snapshot.get("total_stock")).longValue();
    long databaseRemainingStock = ((Number) snapshot.get("stock")).longValue();
    long persistedOrderCount = ((Number) snapshot.get("persisted_orders")).longValue();
    long released = ((Number) snapshot.get("released_orders")).longValue();
    boolean balanced = initialStock == databaseRemainingStock + persistedOrderCount - released;
    long unresolvedReservationCount =
        ((Number) snapshot.get("unresolved_reservations")).longValue();
    // 先释放数据库连接，再访问 Redis。两种存储之间仍可能有在途差异。
    String redisRemainingStock = redis.opsForValue().get("seckill:stock:" + voucherId);
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("voucher_id", voucherId);
    report.put("initial_stock", initialStock);
    report.put("database_remaining", databaseRemainingStock);
    report.put("persisted_orders", persistedOrderCount);
    report.put("released_orders", released);
    report.put("release_details", snapshot.get("release_details"));
    report.put("database_consistent", balanced);
    report.put("unresolved_reservations", unresolvedReservationCount);
    report.put("redis_remaining", redisRemainingStock);
    // 与原报告共用同一次读取和计算。库存键缺失时没有可比较的数值，不能当作剩余零张。
    Long redisDifference =
        redisRemainingStock == null
            ? null
            : databaseRemainingStock
                - Long.parseLong(redisRemainingStock)
                - unresolvedReservationCount;
    report.put("redis_difference", redisDifference);
    report.put("note", "差异可能包含尚未被消费者登记的在途消息；本接口只报告，不覆盖库存");
    // 每次管理端查询或定时巡检计一次观察结果。尚未登记预约的在途请求也能造成暂时差异，
    // 因此这是检查次数，不代表差额大小、故障活动数或实际补偿量。原数据库平衡指标继续单独记录。
    String outcome =
        redisDifference == null ? "missing" : redisDifference == 0 ? "consistent" : "difference";
    metrics.counter(REDIS_CHECKS, "result", outcome).increment();
    metrics
        .counter(
            "citylens.seckill.reconciliations", "result", balanced ? "consistent" : "difference")
        .increment();
    return Result.ok(report);
  }

  @Scheduled(fixedDelay = 60000)
  public void checkActivityInventoryConsistency() {
    for (Long id : seckillVoucherMapper.selectActivityVoucherIds()) {
      try {
        @SuppressWarnings("unchecked")
        Map<String, Object> report =
            (Map<String, Object>) queryInventoryReconciliationReport(id).getData();
        if (report != null && !Boolean.TRUE.equals(report.get("database_consistent"))) {
          log.warn("秒杀库存对账差异: {}", report);
        } else if (report != null && enabled) {
          // 读接口只生成报告。库存基线相符时才自动处理来源明确的终态订单，未知差异留给人工。
          stockRelease.reconcile(id);
        }
      } catch (RuntimeException e) {
        log.warn("秒杀对账暂时不可用: {}", id, e);
      }
    }
  }

  @Override
  public Result queryReservationsForReview() {
    return Result.ok(seckillReservationMapper.selectReviewRequests());
  }

  private enum PublicationMode {
    INITIAL,
    RECOVERY
  }
}
