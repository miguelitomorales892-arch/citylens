package com.citylens.reliability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.citylens.FaultProbe;
import com.citylens.controller.UploadController;
import com.citylens.dto.Result;
import com.citylens.dto.ShopSearchDTO;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Blog;
import com.citylens.entity.Shop;
import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import com.citylens.enums.OrderStatus;
import com.citylens.mapper.SeckillVoucherMapper;
import com.citylens.service.IBlogService;
import com.citylens.service.IFollowService;
import com.citylens.service.IShopService;
import com.citylens.service.IVoucherOrderService;
import com.citylens.service.IVoucherService;
import com.citylens.service.impl.BusinessOutboxServiceImpl;
import com.citylens.service.impl.MediaServiceImpl;
import com.citylens.service.impl.SeckillServiceImpl;
import com.citylens.service.impl.VoucherOrderServiceImpl;
import com.citylens.utils.CacheClient;
import com.citylens.utils.RedisConstants;
import com.citylens.utils.SystemConstants;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Range;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.transaction.support.TransactionTemplate;

// Boot 4 将 HTTP 测试客户端独立成模块，随机端口测试通过下方注解显式启用 RestTestClient。
// 请求会发送到当前测试启动的端口，权限、参数绑定和响应转换仍由真实的 MVC 调用链完成。
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"citylens.reliability.scheduling-enabled=false"})
class ReliabilityIntegrationTest {
  @Autowired RestTestClient http;
  @Autowired JdbcTemplate jdbc;
  @Autowired StringRedisTemplate redis;
  @Autowired VoucherOrderServiceImpl orders;
  @Autowired SeckillServiceImpl coordinator;
  @Autowired MeterRegistry metrics;
  @Autowired IBlogService blogs;
  @Autowired IFollowService follows;
  @Autowired BusinessOutboxServiceImpl outbox;
  @Autowired IShopService shops;
  @Autowired IVoucherService vouchers;
  @Autowired ApplicationContext context;
  @Autowired TransactionTemplate transactions;
  @Autowired RedissonClient redisson;
  @Autowired UploadController uploads;
  @Autowired MediaStorage mediaStorage;
  @Autowired MediaServiceImpl media;

  // Boot 4 将数据源配置移入 JDBC 模块。读取当前测试容器的连接信息，再替换临时库名，
  // 保留原有数据库名称断言，防止迁移测试误用开发环境的连接参数。
  @Autowired DataSourceProperties datasourceProperties;

  private static final long SKU = 900001;
  private static final long OTHER = 900002;

  @BeforeEach
  void isolate() {
    // Hard guard: never run these destructive fixture resets against a user's business
    // database.
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    ReflectionTestUtils.setField(coordinator, "pendingCursor", "-");
    jdbc.update(
        "INSERT IGNORE INTO tb_user(id,phone,nick_name) "
            + "VALUES(1010,'fixture_10','admin'),(1012,'fixture_12','author')");
    jdbc.update("DELETE FROM tb_business_outbox");
    jdbc.update("DELETE FROM tb_seckill_dead_letter");
    jdbc.update("DELETE FROM tb_seckill_reservation WHERE voucher_id IN (?,?)", SKU, OTHER);
    jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id IN (?,?)", SKU, OTHER);
    jdbc.update("DELETE FROM tb_seckill_activity WHERE voucher_id IN (?,?)", SKU, OTHER);
    jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id IN (?,?)", SKU, OTHER);
    jdbc.update("DELETE FROM tb_voucher WHERE id IN (?,?)", SKU, OTHER);
    redis.delete("stream.orders");
    redis.execute(
        (RedisCallback<Object>)
            connection ->
                connection.execute(
                    "XGROUP",
                    "CREATE".getBytes(),
                    "stream.orders".getBytes(),
                    "g1".getBytes(),
                    "0".getBytes(),
                    "MKSTREAM".getBytes()));
    for (long id : new long[] {SKU, OTHER}) {
      redis.delete(
          Arrays.asList(
              "seckill:stock:" + id,
              "seckill:order:" + id,
              "seckill:requests:" + id,
              "seckill:activity:" + id));
      jdbc.update(
          "INSERT INTO "
              + "tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
              + "VALUES(?,1,'test','rules',0,100,1,1)",
          id);
      jdbc.update(
          "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
              + "VALUES(?,1,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(DAY,1,NOW()))",
          id);
      jdbc.update("INSERT INTO tb_seckill_activity(voucher_id,total_stock) VALUES(?,1)", id);
      assertTrue(coordinator.publishActivity(id).getSuccess());
    }
  }

  @AfterEach
  void clearUser() {
    UserHolder.removeUser();
  }

  private static void user(long id) {
    UserDTO user = new UserDTO();
    user.setId(id);
    UserHolder.saveUser(user);
  }

  private List<MapRecord<String, Object, Object>> read() {
    List<MapRecord<String, Object, Object>> list =
        redis
            .opsForStream()
            .read(
                Consumer.from("g1", "test-worker"),
                StreamReadOptions.empty().count(100),
                StreamOffset.create("stream.orders", ReadOffset.lastConsumed()));
    return list == null ? Collections.emptyList() : list;
  }

  private void handle(MapRecord<String, Object, Object> message) {
    ReflectionTestUtils.invokeMethod(coordinator, "handleOrderStreamMessage", message);
  }

  @Test
  void concurrentLastStockAndDuplicateDeliveryRemainConsistent() throws Exception {
    ExecutorService workers = Executors.newFixedThreadPool(12);
    List<Future<Result>> responses = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      final long id = 20000 + i;
      responses.add(
          workers.submit(
              () -> {
                user(id);
                try {
                  return orders.seckillVoucher(SKU);
                } finally {
                  UserHolder.removeUser();
                }
              }));
    }
    long winner = 0;
    Result accepted = null;
    int successes = 0;
    for (int i = 0; i < responses.size(); i++) {
      Result result = responses.get(i).get(15, TimeUnit.SECONDS);
      if (Boolean.TRUE.equals(result.getSuccess())) {
        successes++;
        winner = 20000 + i;
        accepted = result;
      }
    }
    workers.shutdownNow();
    assertEquals(1, successes);
    user(winner);
    assertEquals(accepted.getData(), orders.seckillVoucher(SKU).getData());
    List<MapRecord<String, Object, Object>> messages = read();
    assertEquals(1, messages.size());
    handle(messages.get(0));
    // At-least-once replay after transaction commit must not deduct stock twice.
    redis.opsForStream().add("stream.orders", messages.get(0).getValue());
    handle(read().get(0));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
    assertEquals(
        "SUCCESS", coordinator.queryReservationState(((Number) accepted.getData()).longValue()));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
  }

  @Test
  void hundredBuyersGetTenOrdersEvenWhenCommittedMessageIsReclaimed() throws Exception {
    // 测试上下文可能已统计过其他券，只比较本轮增量，并确保在发请求前能拿到基线。
    var acceptedCount =
        metrics.get("citylens.seckill.admissions").tag("result", "accepted").counter();
    var soldOutCount =
        metrics.get("citylens.seckill.admissions").tag("result", "sold_out").counter();
    double acceptedBefore = acceptedCount.count();
    double soldOutBefore = soldOutCount.count();
    // 复用隔离库的免费券，通过活动恢复流程把两张表中的十份库存发布到 Redis。
    // 关闭后台调度后，入口受理和消息履约可以分开观察，避免消费者抢先处理测试消息。
    jdbc.update("UPDATE tb_seckill_voucher SET stock=10 WHERE voucher_id=?", SKU);
    jdbc.update("UPDATE tb_seckill_activity SET total_stock=10 WHERE voucher_id=?", SKU);
    assertTrue(coordinator.recoverActivity(SKU).getSuccess());
    Map<Long, Long> accepted = submitHundredBuyers();
    assertEquals(10.0, acceptedCount.count() - acceptedBefore);
    assertEquals(90.0, soldOutCount.count() - soldOutBefore);
    assertEquals(10, accepted.size());
    assertEquals(10L, accepted.values().stream().distinct().count());
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(10, remainingStock());
    for (Map.Entry<Long, Long> winner : accepted.entrySet()) {
      // 在售罄后重发，判重必须优先于库存判断。仅返回成功仍可能产生新订单，因此要对单号。
      user(winner.getKey());
      Result<?> repeated = orders.seckillVoucher(SKU);
      assertTrue(repeated.getSuccess());
      assertEquals(winner.getValue(), repeated.getData());
    }
    UserHolder.removeUser();
    assertEquals(10L, redis.opsForStream().size(SeckillServiceImpl.STREAM));
    List<MapRecord<String, Object, Object>> messages = read();
    assertEquals(10, messages.size());

    // 只完成首条消息的真实预约登记及订单事务，模拟原消费者在回写展示状态和 ACK 前退出。
    // 此时数据库还剩 9 张，若重放重复扣减就会立刻暴露，不能让零库存条件掩盖问题。
    MapRecord<String, Object, Object> first = messages.getFirst();
    long orderId = Long.parseLong(first.getValue().get("id").toString());
    long userId = Long.parseLong(first.getValue().get("userId").toString());
    VoucherOrder committed = new VoucherOrder().setId(orderId).setUserId(userId).setVoucherId(SKU);
    ReflectionTestUtils.invokeMethod(coordinator, "registerAndValidateReservation", committed);
    // 登记资格只说明预占已受理，此时还没有创建订单，更不能计入订单或付款统计。
    assertTrue(seckillOrderEvents(orderId).isEmpty());
    // 用消息编号限定待确认范围。只核对整组总数，无法判断被确认的是否恰好是首条。
    assertEquals("PROCESSING", coordinator.queryReservationState(orderId));
    var firstOnly = Range.closed(first.getId().getValue(), first.getId().getValue());
    // 从执行真实建单事务开始计时，提交后故意跳过原消费者的状态回写和 ACK。
    // 发现耗时包含此次提交与下方交叉核对，不包括前面百人并发抢券的准备时间。
    var probe = FaultProbe.start("commit");
    orders.persistSeckill(committed);
    long createdEventId = assertFreeSeckillCreated(orderId, userId);
    assertEquals("SUCCESS", coordinator.queryReservationState(orderId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE id=? AND user_id=? AND voucher_id=?",
            Integer.class,
            orderId,
            userId,
            SKU));
    assertEquals(9, remainingStock());
    String requestKey = "seckill:request:" + orderId;
    assertEquals("PROCESSING", redis.opsForHash().get(requestKey, "state"));
    assertEquals(
        10L, redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages());
    assertEquals(1, redis.opsForStream().pending("stream.orders", "g1", firstOnly, 1).size());
    probe.detected();

    // 接管同一条 pending 记录，不重新 XADD。只把本次认领等待缩短到零，避免依赖休眠。
    List<MapRecord<String, Object, Object>> claimed =
        ReflectionTestUtils.invokeMethod(
            coordinator, "claim", "replacement", Duration.ZERO, first.getId());
    assertEquals(1, claimed.size());
    assertEquals(first.getId(), claimed.getFirst().getId());
    handle(claimed.getFirst());
    assertEquals(9, remainingStock());
    // 既要数量不变，也要沿用第一次提交的事件编号，否则下游按编号去重时仍会多算一单。
    assertEquals(createdEventId, assertFreeSeckillCreated(orderId, userId));
    // 建单已提交但未 ACK 时重放，不能再次通知买家，更不能误发给其他参与者。
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_inbox WHERE kind='SECKILL'"
                + " AND target_id=? AND recipient_id=?",
            Integer.class,
            orderId,
            userId));
    assertEquals("SUCCESS", redis.opsForHash().get(requestKey, "state"));
    assertEquals(9L, redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages());
    // 只有原消息已确认、原订单仍只有首次流转、展示状态已修正，才能记一条恢复。
    // 后九条属于正常首次消费，单独执行，不混入本次接管的耗时或补偿数量。
    assertTrue(redis.opsForStream().pending("stream.orders", "g1", firstOnly, 1).isEmpty());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?", Integer.class, orderId));
    probe.restored(1);
    messages.stream().skip(1).forEach(this::handle);

    // 免费券的 PAID 代表领取完成。逐笔核对订单归属，防止只查总数而漏掉串单或重复用户。
    List<VoucherOrder> saved = orders.query().eq("voucher_id", SKU).list();
    assertEquals(10, saved.size());
    assertEquals(
        accepted,
        saved.stream().collect(Collectors.toMap(VoucherOrder::getUserId, VoucherOrder::getId)));
    for (VoucherOrder order : saved) {
      assertTrue(OrderStatus.PAID.matches(order.getStatus()));
      assertEquals("SUCCESS", coordinator.queryReservationState(order.getId()));
      assertFreeSeckillCreated(order.getId(), order.getUserId());
    }
    assertEquals(0, remainingStock());
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(0L, redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages());
  }

  private int remainingStock() {
    return jdbc.queryForObject(
        "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, SKU);
  }

  private List<Map<String, Object>> seckillOrderEvents(long orderId) {
    // 同一订单还可能有秒杀履约任务。限定建单、支付和超时三类事件，避免把后台任务算成订单。
    return jdbc.queryForList(
        "SELECT id,kind,user_id FROM tb_business_outbox WHERE aggregate_id=?"
            + " AND kind IN ('ORDER_CREATED','ORDER_PAID','ORDER_EXPIRE') ORDER BY id",
        orderId);
  }

  private long assertFreeSeckillCreated(long orderId, long buyer) {
    // 免费券进入 PAID 只代表领取成功。应有且仅有一条属于买家的创建事件，
    // 不得生成付款成功或延迟关单事件，否则会误增交易量或误关免费订单。
    List<Map<String, Object>> events = seckillOrderEvents(orderId);
    assertEquals(1, events.size());
    Map<String, Object> event = events.getFirst();
    assertEquals("ORDER_CREATED", event.get("kind"));
    assertEquals(buyer, ((Number) event.get("user_id")).longValue());
    return ((Number) event.get("id")).longValue();
  }

  private Map<Long, Long> submitHundredBuyers() throws Exception {
    // 每个虚拟线程代表一个已登录的测试用户。所有任务到达起跑线后同时放行，
    // 通过 Future 收集每次调用的真实结果，服务异常不能被算成正常的售罄拒绝。
    CountDownLatch ready = new CountDownLatch(100);
    CountDownLatch start = new CountDownLatch(1);
    Map<Long, Future<Result<?>>> replies = new HashMap<>();
    Map<Long, Long> accepted = new HashMap<>();
    try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        for (long i = 0; i < 100; i++) {
          long buyer = 32000 + i;
          replies.put(
              buyer,
              workers.submit(
                  () -> {
                    user(buyer);
                    try {
                      ready.countDown();
                      start.await();
                      return orders.seckillVoucher(SKU);
                    } finally {
                      UserHolder.removeUser();
                    }
                  }));
        }
        assertTrue(ready.await(15, TimeUnit.SECONDS));
      } finally {
        // 即使准备阶段超时也要放行，避免线程池关闭时一直等待未释放的任务。
        start.countDown();
      }
      for (Map.Entry<Long, Future<Result<?>>> reply : replies.entrySet()) {
        Result<?> result = reply.getValue().get(15, TimeUnit.SECONDS);
        if (Boolean.TRUE.equals(result.getSuccess())) {
          accepted.put(reply.getKey(), ((Number) result.getData()).longValue());
        } else {
          assertEquals("库存不足", result.getErrorMsg());
        }
      }
    }
    return accepted;
  }

  @Test
  void poisonMessageIsQuarantinedAndCompensationIsIdempotent() {
    user(21001);
    Result first = orders.seckillVoucher(SKU);
    assertTrue(first.getSuccess());
    jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=?", SKU);
    MapRecord<String, Object, Object> bad = read().get(0);
    for (int i = 0; i < 5; i++) {
      handle(bad);
    }
    long id = ((Number) first.getData()).longValue();
    assertEquals("REVIEW", coordinator.queryReservationState(id));
    // Redis 预占成功后数据库库存不足。五次履约均未建单，任何一次也不能留下创建事件。
    assertTrue(seckillOrderEvents(id).isEmpty());
    user(21002);
    assertTrue(orders.seckillVoucher(OTHER).getSuccess());
    handle(read().get(0));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, OTHER));
    // 计数器在整个测试上下文中复用，比较本次增量。使用 get 查询已注册的计数器，
    // 防止测试自行创建缺失的指标，掩盖应用启动时没有登记零值的问题。
    String metric = "citylens.seckill.compensations";
    var failed = metrics.get(metric).tag("result", "failed").counter();
    var applied = metrics.get(metric).tag("result", "applied").counter();
    var noop = metrics.get(metric).tag("result", "noop").counter();
    double initialFailures = failed.count();
    double initialApplied = applied.count();
    double initialNoops = noop.count();
    // 先移除当前券的库存键，Lua 无法安全补偿。数据库仍保存已确认的失败，不能虚构一次成功。
    String stockKey = "seckill:stock:" + SKU;
    String reservedStock = redis.opsForValue().get(stockKey);
    assertEquals("0", reservedStock);
    assertTrue(redis.delete(stockKey));
    assertFalse(coordinator.markReservationFailedAndCompensateRedis(id).getSuccess());
    assertEquals("FAILED", coordinator.queryReservationState(id));
    assertEquals(initialFailures + 1, failed.count());
    assertEquals(initialApplied, applied.count());
    assertNull(redis.opsForValue().get(stockKey));
    // 仅恢复测试前留存的预扣余量，再执行原补偿。第二次请求应只记录 noop，不能多加库存。
    redis.opsForValue().set(stockKey, reservedStock);
    assertTrue(coordinator.markReservationFailedAndCompensateRedis(id).getSuccess());
    assertTrue(coordinator.markReservationFailedAndCompensateRedis(id).getSuccess());
    assertEquals(initialApplied + 1, applied.count());
    assertEquals(initialNoops + 1, noop.count());
    assertEquals(initialFailures + 1, failed.count());
    assertEquals("1", redis.opsForValue().get("seckill:stock:" + SKU));
    // 已确认失败并补偿后，即使旧消息重投，也不能复活订单或生成虚假的创建事件。
    handle(bad);
    assertTrue(seckillOrderEvents(id).isEmpty());
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
  }

  @Test
  void restartClaimsAnotherConsumersPendingMessage() {
    user(22001);
    assertTrue(orders.seckillVoucher(SKU).getSuccess());
    List<MapRecord<String, Object, Object>> abandoned = read();
    assertEquals(1, abandoned.size());
    List<MapRecord<String, Object, Object>> claimed =
        ReflectionTestUtils.invokeMethod(
            coordinator, "claim", "replacement", Duration.ZERO, abandoned.get(0).getId());
    assertEquals(1, claimed.size());
    handle(claimed.get(0));
    assertEquals(0L, redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages());
  }

  @Test
  @SuppressWarnings("unchecked")
  void recoveryDoesNotResellLastOrderCompletedJustBeforePause() {
    // 只在写 PREPARING 的瞬间插入一笔真实抢购并完成履约，稳定重放断点时序，不依赖线程快慢。
    String key = "seckill:activity:" + SKU;
    StringRedisTemplate gate = mock(StringRedisTemplate.class, delegatesTo(redis));
    HashOperations<String, Object, Object> hash =
        mock(HashOperations.class, delegatesTo(redis.opsForHash()));
    doReturn(hash).when(gate).opsForHash();
    doAnswer(
            invocation -> {
              user(23003);
              assertTrue(orders.seckillVoucher(SKU).getSuccess());
              handle(read().get(0));
              redis.opsForHash().put(key, "state", "PREPARING");
              return null;
            })
        .when(hash)
        .put(key, "state", "PREPARING");

    // 使用单独的恢复实例，避免代理影响真实下单、消费线程或其他测试。
    SeckillServiceImpl recovery =
        new SeckillServiceImpl(
            gate,
            transactions,
            redisson,
            context.getBeanProvider(IVoucherOrderService.class),
            new SimpleMeterRegistry());
    context.getAutowireCapableBeanFactory().autowireBean(recovery);
    assertTrue(recovery.recoverActivity(SKU).getSuccess());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, SKU));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    user(23004);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
  }

  @Test
  void unreadAndPendingOrdersBothBlockRecovery() {
    // 消息从未读转入待确认队列时，任意一种在途状态都不允许重开入口。
    user(23005);
    assertTrue(orders.seckillVoucher(SKU).getSuccess());
    assertFalse(coordinator.recoverActivity(SKU).getSuccess());
    assertEquals("PREPARING", redis.opsForHash().get("seckill:activity:" + SKU, "state"));
    MapRecord<String, Object, Object> pending = read().get(0);
    assertFalse(coordinator.recoverActivity(SKU).getSuccess());
    assertEquals("PREPARING", redis.opsForHash().get("seckill:activity:" + SKU, "state"));
    handle(pending);
    assertTrue(coordinator.recoverActivity(SKU).getSuccess());
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
  }

  @Test
  void losingEitherBuyerIndexDoesNotSpendAnotherSlot() {
    // 留两张库存，避免“刚好售罄”掩盖重复预占。普通重试和索引丢失后的重试都要返回原号。
    jdbc.update("UPDATE tb_seckill_voucher SET stock=2 WHERE voucher_id=?", SKU);
    jdbc.update("UPDATE tb_seckill_activity SET total_stock=2 WHERE voucher_id=?", SKU);
    assertTrue(coordinator.recoverActivity(SKU).getSuccess());
    user(23006);
    Object original = orders.seckillVoucher(SKU).getData();
    assertNotNull(original);
    handle(read().get(0));
    Long length = redis.opsForStream().size("stream.orders");
    redis.delete("seckill:order:" + SKU);
    assertEquals(original, orders.seckillVoucher(SKU).getData());
    assertEquals(original.toString(), redis.opsForHash().get("seckill:requests:" + SKU, "23006"));

    // 反过来只丢失订单映射时，现有集合仍应拦住重复请求，已落库的订单号可由数据库找回。
    assertTrue(coordinator.recoverActivity(SKU).getSuccess());
    redis.delete("seckill:requests:" + SKU);
    assertEquals(original, orders.seckillVoucher(SKU).getData());
    assertEquals("1", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(length, redis.opsForStream().size("stream.orders"));
    user(23007);
    assertTrue(orders.seckillVoucher(SKU).getSuccess());
    handle(read().get(0));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
  }

  @Test
  void cancellingOrdinaryOrderUsesOriginalPriceEvenAfterItBecomesFree() {
    // 同一张券可以调整售价，已下单的用户仍应能取消自己那笔付费订单。
    user(24002);
    jdbc.update("UPDATE tb_voucher SET type=0,pay_value=100 WHERE id=?", SKU);
    long id = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
    jdbc.update("UPDATE tb_voucher SET pay_value=0 WHERE id=?", SKU);
    assertTrue(orders.cancelUnpaidOrdinaryOrder(id).getSuccess());
    assertEquals(4, orders.getById(id).getStatus());
    assertTrue(orders.cancelUnpaidOrdinaryOrder(id).getSuccess());
  }

  @Test
  void changingVoucherTypeDoesNotMakeSeckillOrderCancellable() {
    // 保留秒杀单的待付款状态，只变更商品资料，确认取消接口不会绕过原订单类型。
    user(24003);
    jdbc.update("UPDATE tb_voucher SET pay_value=100 WHERE id=?", SKU);
    long id = ((Number) orders.seckillVoucher(SKU).getData()).longValue();
    handle(read().get(0));
    jdbc.update("UPDATE tb_voucher SET type=0 WHERE id=?", SKU);
    assertFalse(orders.cancelUnpaidOrdinaryOrder(id).getSuccess());
    assertEquals(1, orders.getById(id).getStatus());
  }

  @Test
  void legacyCancellationFallsBackOnlyForMissingFields() {
    // 老数据没有快照时沿用券资料；仅缺金额时不能把已有的秒杀类型覆盖成普通券。
    user(24004);
    jdbc.update("UPDATE tb_voucher SET type=0,pay_value=100 WHERE id=?", SKU);
    long id = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
    jdbc.update(
        "UPDATE tb_voucher_order SET pay_value_snapshot=NULL,voucher_type_snapshot=1 WHERE id=?",
        id);
    assertFalse(orders.cancelUnpaidOrdinaryOrder(id).getSuccess());
    jdbc.update("UPDATE tb_voucher_order SET voucher_type_snapshot=NULL WHERE id=?", id);
    assertTrue(orders.cancelUnpaidOrdinaryOrder(id).getSuccess());
  }

  @SuppressWarnings("unchecked")
  private List<Long> listedVoucherIds(long shopId) {
    // 走用户读取目录的真实缓存链路，避免直接查库时漏掉已经缓存的旧 ID 列表。
    List<Voucher> list = (List<Voucher>) vouchers.queryVoucherOfShop(shopId).getData();
    return list.stream().map(Voucher::getId).collect(Collectors.toList());
  }

  @Test
  void bothVoucherKindsRefreshWarmCatalogWithoutCanal() {
    user(1010);
    long shop = 3L;
    String key = "cache:voucher-list:" + shop;
    Voucher ordinary =
        new Voucher()
            .setShopId(shop)
            .setTitle("回归普通券")
            .setRules("测试")
            .setPayValue(1L)
            .setActualValue(2L);
    Voucher flash =
        new Voucher()
            .setShopId(shop)
            .setTitle("回归秒杀券")
            .setRules("测试")
            .setPayValue(1L)
            .setActualValue(2L)
            .setStock(1)
            .setBeginTime(LocalDateTime.now().minusHours(1))
            .setEndTime(LocalDateTime.now().plusHours(1));
    try {
      // 每次写入前都有旧目录，两个接口都必须在事务提交后立即对下一次查询可见。
      List<Long> before = listedVoucherIds(shop);
      assertTrue(vouchers.createVoucher(ordinary).getSuccess());
      assertFalse(before.contains(ordinary.getId()));
      assertTrue(listedVoucherIds(shop).contains(ordinary.getId()));
      assertTrue(vouchers.createSeckillVoucher(flash).getSuccess());
      assertTrue(listedVoucherIds(shop).contains(flash.getId()));

      // 记录首次失效后的版本，再经本地投递重放，验证持久任务确实能再次驱逐该目录。
      String version = redis.opsForValue().get(key + ":version");
      outbox.relayOutboxBatch();
      assertNotEquals(version, redis.opsForValue().get(key + ":version"));
      assertEquals(
          2,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_business_outbox WHERE kind='VOUCHER_LIST_INVALIDATE' "
                  + "AND aggregate_id=? AND state='DONE'",
              Integer.class,
              shop));
    } finally {
      // 只清理本轮自动生成的券及其目录，避免污染其他测试的预置店铺。
      jdbc.update("DELETE FROM tb_seckill_activity WHERE voucher_id=?", flash.getId());
      jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=?", flash.getId());
      jdbc.update("DELETE FROM tb_voucher WHERE id IN (?,?)", ordinary.getId(), flash.getId());
      context.getBean(CacheClient.class).invalidate(key);
    }
  }

  @SuppressWarnings("unchecked")
  private List<Long> nearbyShopIds(int type, double x, double y) {
    // 通过附近店铺接口验证返回的门店，既覆盖 GEO 命中，也覆盖缺索引时的数据库查询。
    List<Shop> page = (List<Shop>) shops.queryShopByType(type, 1, x, y).getData();
    return page.stream().map(Shop::getId).collect(Collectors.toList());
  }

  @Test
  void nearbyResultsFollowNewShopMoveAndCategoryChange() {
    // 隔离两类店铺，用远处的成员预置索引，避免空键直接回退数据库，掩盖旧索引问题。
    String oldKey = RedisConstants.SHOP_GEO_KEY + 9101;
    String newKey = RedisConstants.SHOP_GEO_KEY + 9102;
    Shop shop =
        new Shop()
            .setTypeId(9101L)
            .setName("位置回归")
            .setImages("img")
            .setArea("test")
            .setAddress("test")
            .setX(120.0)
            .setY(30.0)
            .setAvgPrice(1L)
            .setScore(50)
            .setSold(0)
            .setComments(0);
    try {
      redis.opsForGeo().add(oldKey, new Point(110, 20), "9999991");
      assertTrue(shops.saveShop(shop).getSuccess());
      Long id = shop.getId();
      assertTrue(nearbyShopIds(9101, 120, 30).contains(id));

      // 每次变更前都模拟已有索引，让同类迁址和跨类迁址分别命中旧数据。
      redis.opsForGeo().add(oldKey, new Point(120, 30), id.toString());
      assertTrue(shops.update(new Shop().setId(id).setX(121.0)).getSuccess());
      assertFalse(nearbyShopIds(9101, 120, 30).contains(id));
      assertTrue(nearbyShopIds(9101, 121, 30).contains(id));
      redis.opsForGeo().add(oldKey, new Point(121, 30), id.toString());
      redis.opsForGeo().add(newKey, new Point(110, 20), "9999992");
      assertTrue(shops.update(new Shop().setId(id).setTypeId(9102L)).getSuccess());
      outbox.relayOutboxBatch();
      assertFalse(nearbyShopIds(9101, 121, 30).contains(id));
      assertTrue(nearbyShopIds(9102, 121, 30).contains(id));
    } finally {
      redis.delete(Arrays.asList(oldKey, newKey));
      jdbc.update("DELETE FROM tb_shop WHERE id=?", shop.getId());
    }
  }

  @Test
  void fiveKilometerSearchKeepsBoundaryAndWrappedLongitudes() {
    // 独立分类不含其他店铺。只改变坐标，用已知距离核对数据库的粗筛和精筛。
    long id = 911007L;
    jdbc.update(
        "INSERT INTO tb_shop(id,name,type_id,images,area,address,x,y,avg_price,sold,comments,score)"
            + " VALUES(?,'距离回归',9103,'img','test','test',120.149192,30.316078,1,0,0,50)",
        id);
    try {
      assertTrue(nearbyShopIds(9103, 120.149192, 30.271128).contains(id)); // 约 4998 米
      assertFalse(nearbyShopIds(9103, 120.149192, 30.271100).contains(id)); // 约 5001 米
      // 赤道附近跨过 180 度经线的两点相距约 2.22 公里，不能按经度数值直接截掉。
      // 商铺表的经纬度列为无符号数，西经放在请求端，店铺仍使用合法的东经坐标。
      jdbc.update("UPDATE tb_shop SET x=179.99,y=0 WHERE id=?", id);
      assertTrue(nearbyShopIds(9103, -179.99, 0).contains(id));
      // 搜索圆覆盖北极时，经度相差 180 度的点也可能非常近。
      jdbc.update("UPDATE tb_shop SET x=180,y=89.99 WHERE id=?", id);
      assertTrue(nearbyShopIds(9103, 0, 89.99).contains(id));
    } finally {
      jdbc.update("DELETE FROM tb_shop WHERE id=?", id);
    }
  }

  private Result outboxPage(String parameters, String token) {
    // 直接使用客户端的认证头和响应解码。参数非法仍应由服务端返回业务失败，不能混入 HTTP 失败。
    return http.get()
        .uri("/ops/outbox" + parameters)
        .header("Authorization", token)
        .exchange()
        .expectStatus()
        .isOk()
        .returnResult(Result.class)
        .getResponseBody();
  }

  @Test
  void adminQueueOnlyReturnsTheOrderReferenceNeededForFulfillment() {
    jdbc.update(
        "INSERT INTO tb_business_outbox(kind,aggregate_id,user_id,state) "
            + "VALUES('FOLLOW',201,202,'REVIEW'),('SECKILL_FULFILL',203,204,'REVIEW')");
    String token = "test-outbox-fields";
    redis.opsForHash().put("login:token:" + token, "id", "1010");
    try {
      List<?> rows = (List<?>) outboxPage("?state=REVIEW", token).getData();
      assertEquals(2, rows.size());
      Map<?, ?> follow = (Map<?, ?>) rows.get(0);
      Map<?, ?> order = (Map<?, ?>) rows.get(1);
      assertFalse(follow.containsKey("user_id"));
      assertFalse(follow.containsKey("aggregate_id"));
      assertFalse(order.containsKey("user_id"));
      assertEquals("203", order.get("aggregate_id").toString());
    } finally {
      redis.delete("login:token:" + token);
    }
  }

  @Test
  void adminCanFindReviewEventBeyondFirstHundredUnfinishedEvents() {
    // 前 100 条等待消费，第 101 条待核对，最后插入的已完成任务必须从列表和总数中同时排除。
    jdbc.update(
        "INSERT INTO tb_business_outbox(kind,aggregate_id,state) "
            + "WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<100) "
            + "SELECT 'LIKE',n,'SENT' FROM seq");
    jdbc.update(
        "INSERT INTO tb_business_outbox(kind,aggregate_id,state) "
            + "VALUES('LIKE',101,'REVIEW'),('LIKE',102,'DONE')");
    String token = "test-outbox-page";
    redis.opsForHash().put("login:token:" + token, "id", "1010");
    try {
      assertEquals(100, ((List<?>) outboxPage("", token).getData()).size());
      Result next = outboxPage("?page=2", token);
      List<?> rows = (List<?>) next.getData();
      assertEquals(1, rows.size());
      assertEquals("REVIEW", ((Map<?, ?>) rows.get(0)).get("state"));
      assertEquals(101L, next.getTotal());
      Result filtered = outboxPage("?state=REVIEW&size=1", token);
      assertEquals(1L, filtered.getTotal());
      assertEquals(rows, filtered.getData());
      assertFalse(outboxPage("?page=0", token).getSuccess());
      assertFalse(outboxPage("?size=101", token).getSuccess());
      assertFalse(outboxPage("?state=DONE", token).getSuccess());
      assertFalse(outboxPage("?state=UNKNOWN", token).getSuccess());
    } finally {
      redis.delete("login:token:" + token);
    }
  }

  @Test
  void inventoryReportKeepsOneSnapshotWhenFulfillmentCommitsDuringTheRead() {
    user(23008);
    Result<?> accepted = orders.seckillVoucher(SKU);
    assertTrue(accepted.getSuccess());
    MapRecord<String, Object, Object> message = read().get(0);
    VoucherOrder pending =
        new VoucherOrder()
            .setId(((Number) accepted.getData()).longValue())
            .setVoucherId(SKU)
            .setUserId(23008L);
    ReflectionTestUtils.invokeMethod(coordinator, "registerAndValidateReservation", pending);

    // 精确控制提交窗口。库存查询返回后，在另一连接完成整笔履约，再让对账读取明细。
    // 若各自查询库存和订单，旧库存 1 加上新订单 1 会把最后一张券误报为超卖。
    SeckillVoucherMapper actual = context.getBean(SeckillVoucherMapper.class);
    SeckillVoucherMapper gate = mock(SeckillVoucherMapper.class, delegatesTo(actual));
    doAnswer(
            invocation -> {
              var snapshot = actual.selectInventory(SKU);
              CompletableFuture.runAsync(() -> handle(message)).get(10, TimeUnit.SECONDS);
              return snapshot;
            })
        .when(gate)
        .selectInventory(SKU);
    SeckillServiceImpl reader =
        new SeckillServiceImpl(
            redis,
            transactions,
            redisson,
            context.getBeanProvider(IVoucherOrderService.class),
            new SimpleMeterRegistry());
    context.getAutowireCapableBeanFactory().autowireBean(reader);
    ReflectionTestUtils.setField(reader, "seckillVoucherMapper", gate);
    try {
      Map<?, ?> before = (Map<?, ?>) reader.queryInventoryReconciliationReport(SKU).getData();
      assertEquals(true, before.get("database_consistent"));
      assertEquals(1L, before.get("database_remaining"));
      assertEquals(0L, before.get("persisted_orders"));
      assertEquals(1L, before.get("unresolved_reservations"));
      assertEquals(0L, before.get("redis_difference"));
      List<?> details = (List<?>) before.get("release_details");
      assertEquals(1, details.size());
      assertEquals("PROCESSING", ((Map<?, ?>) details.get(0)).get("issue"));
    } finally {
      reader.stop();
    }
    Map<?, ?> after = (Map<?, ?>) coordinator.queryInventoryReconciliationReport(SKU).getData();
    assertEquals(true, after.get("database_consistent"));
    assertEquals(0L, after.get("database_remaining"));
    assertEquals(1L, after.get("persisted_orders"));
    assertEquals(0L, after.get("unresolved_reservations"));
    assertEquals(0L, after.get("redis_difference"));
    assertEquals(List.of(), after.get("release_details"));
  }

  @Test
  void missingRedisStockFailsClosedAndRecoveryRestoresPurchaseQualifications() {
    // 观察同一活动从在途差异、库存键缺失到恢复一致的全过程，分别核对报告和独立指标。
    String metric = "citylens.seckill.redis.checks";
    var difference = metrics.get(metric).tag("result", "difference").counter();
    var missing = metrics.get(metric).tag("result", "missing").counter();
    var consistent = metrics.get(metric).tag("result", "consistent").counter();
    double beforeDifference = difference.count();
    double beforeMissing = missing.count();
    double beforeConsistent = consistent.count();
    user(23001);
    Result result = orders.seckillVoucher(SKU);
    // Lua 已扣减最后一张券，Stream 尚未消费，数据库仍有一张。两项对账的含义必须分开。
    Map<?, ?> inflight = (Map<?, ?>) coordinator.queryInventoryReconciliationReport(SKU).getData();
    assertEquals(true, inflight.get("database_consistent"));
    assertEquals(1L, inflight.get("redis_difference"));
    assertEquals(beforeDifference + 1, difference.count());
    handle(read().get(0));
    redis.delete(
        Arrays.asList(
            "seckill:stock:" + SKU,
            "seckill:order:" + SKU,
            "seckill:requests:" + SKU,
            "seckill:activity:" + SKU));
    user(23002);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
    Map<?, ?> absent = (Map<?, ?>) coordinator.queryInventoryReconciliationReport(SKU).getData();
    assertNull(absent.get("redis_difference"));
    assertEquals(beforeMissing + 1, missing.count());
    assertEquals(beforeConsistent, consistent.count());
    assertTrue(coordinator.recoverActivity(SKU).getSuccess());
    user(23001);
    assertEquals(result.getData(), orders.seckillVoucher(SKU).getData());
    user(23002);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
    @SuppressWarnings("unchecked")
    Map<String, Object> report =
        (Map<String, Object>) coordinator.queryInventoryReconciliationReport(SKU).getData();
    assertEquals(true, report.get("database_consistent"));
    assertEquals(0L, report.get("redis_difference"));
    assertEquals(beforeConsistent + 1, consistent.count());
    assertEquals(beforeDifference + 1, difference.count());
    assertEquals(beforeMissing + 1, missing.count());
  }

  @Test
  void ordinaryCancellationAllowsReorderAndSnapshotSurvivesPriceChanges() {
    jdbc.update("UPDATE tb_voucher SET type=0,pay_value=100 WHERE id=?", SKU);
    user(24001);
    Result created = orders.orderOrdinaryVoucher(SKU);
    assertTrue(created.getSuccess());
    long cancelled = ((Number) created.getData()).longValue();
    assertEquals(created.getData(), orders.orderOrdinaryVoucher(SKU).getData());
    // 先取消未付款订单再重新下单。已入账时不能仅靠回写订单状态绕过渠道流水。
    assertTrue(orders.cancelUnpaidOrdinaryOrder(cancelled).getSuccess());
    Result reordered = orders.orderOrdinaryVoucher(SKU);
    assertTrue(reordered.getSuccess());
    assertNotEquals(created.getData(), reordered.getData());
    long id = ((Number) reordered.getData()).longValue();
    jdbc.update("UPDATE tb_voucher SET pay_value=200,title='changed' WHERE id=?", SKU);
    assertFalse(orders.payMockOrder(id, 200L).getSuccess());
    assertTrue(orders.payMockOrder(id, 100L).getSuccess());
    assertEquals(100L, orders.getById(id).getPayValueSnapshot());
    assertFalse(orders.cancelUnpaidOrdinaryOrder(id).getSuccess());
  }

  @Test
  void explicitLikesAndFollowsAreIdempotentAndFeedIsRecoverable() {
    jdbc.update("DELETE FROM tb_follow_edge WHERE user_id=1010 AND follow_user_id=1012");
    user(1010);
    assertTrue(follows.follow(1012L, true).getSuccess());
    assertTrue(follows.follow(1012L, true).getSuccess());
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_follow_edge WHERE user_id=1010 AND follow_user_id=1012",
            Long.class));
    Blog blog = new Blog().setShopId(1L).setTitle("isolation test").setContent("test");
    user(1012);
    Result saved = blogs.saveBlog(blog);
    assertTrue(saved.getSuccess());
    long id = ((Number) saved.getData()).longValue();
    user(1010);
    assertTrue(blogs.setBlogLike(id, true).getSuccess());
    assertTrue(blogs.setBlogLike(id, true).getSuccess());
    assertEquals(1L, jdbc.queryForObject("SELECT liked FROM tb_blog WHERE id=?", Long.class, id));
    outbox.relayOutboxBatch();
    assertNotNull(redis.opsForZSet().score("feed:1010", String.valueOf(id)));
    assertTrue(blogs.setBlogLike(id, false).getSuccess());
    assertTrue(blogs.setBlogLike(id, false).getSuccess());
    assertEquals(0L, jdbc.queryForObject("SELECT liked FROM tb_blog WHERE id=?", Long.class, id));
  }

  @Test
  void httpAuthorizationAndPendingRequestOwnershipAreEnforced() {
    // Spring 7 已移除旧请求工厂的 setOutputStreaming 开关。RestTestClient 能直接断言
    // 401 和 403，无需为读取错误响应而手工修改整个测试上下文的请求工厂。
    http.get().uri("/shop/1").exchange().expectStatus().isOk();
    http.post().uri("/shop").body(new Shop()).exchange().expectStatus().isUnauthorized();
    user(25001);
    Result result = orders.seckillVoucher(SKU);
    long id = ((Number) result.getData()).longValue();
    assertTrue(coordinator.queryReservationStatus(id, 25001).getSuccess());
    assertFalse(coordinator.queryReservationStatus(id, 25002).getSuccess());
    Map<String, String> identity = new HashMap<>();
    identity.put("id", "1012");
    identity.put("nickName", "test");
    redis.opsForHash().putAll("login:token:isolation-non-admin", identity);
    http.put()
        .uri("/shop")
        .header("authorization", "isolation-non-admin")
        .body(new Shop())
        .exchange()
        .expectStatus()
        .isForbidden();
  }

  @Test
  void reservationStreamFollowsTheOwnerThroughFulfillment() throws Exception {
    // 使用真实随机端口，让两份会话经过令牌恢复和订单归属校验。直接调用服务方法无法验证
    // 浏览器是否能在连接保持期间先收到排队通知，再从同一条连接读到履约结果。
    String owner = reservationToken(25101);
    String stranger = reservationToken(25102);
    try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        ExecutorService readers = Executors.newVirtualThreadPerTaskExecutor()) {
      user(25101);
      long id = ((Number) orders.seckillVoucher(SKU).getData()).longValue();
      UserHolder.removeUser();
      HttpResponse<InputStream> denied = subscribe(client, stranger, id);
      try (InputStream body = denied.body()) {
        assertEquals(404, denied.statusCode());
      }
      HttpResponse<InputStream> events = subscribe(client, owner, id);
      try (InputStream body = events.body()) {
        assertEquals(200, events.statusCode());
        assertTrue(
            events.headers().firstValue("content-type").orElse("").startsWith("text/event-stream"));
        BufferedReader reader =
            new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        assertEquals(0, awaitReservation(readers, reader, id, "PROCESSING"));
        // 先读完首帧再推进实际订单事务，避免服务端首次轮询时就已履约，掩盖漏推问题。
        handle(read().getFirst());
        assertTrue(awaitReservation(readers, reader, id, "SUCCESS") > 0);
      }
      // 同一订单从 Redis 预占切换为 MySQL 持久预约后，仍必须对他人隐藏。
      HttpResponse<InputStream> deniedAfterCommit = subscribe(client, stranger, id);
      try (InputStream body = deniedAfterCommit.body()) {
        assertEquals(404, deniedAfterCommit.statusCode());
      }
    } finally {
      redis.delete(
          List.of(RedisConstants.LOGIN_USER_KEY + owner, RedisConstants.LOGIN_USER_KEY + stranger));
    }
  }

  @Test
  void reservationStreamStopsAfterLogoutBeforeFulfillment() throws Exception {
    String owner = reservationToken(25104);
    try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        ExecutorService readers = Executors.newVirtualThreadPerTaskExecutor()) {
      user(25104);
      long id = ((Number) orders.seckillVoucher(SKU).getData()).longValue();
      UserHolder.removeUser();
      HttpResponse<InputStream> events = subscribe(client, owner, id);
      try (InputStream body = events.body()) {
        assertEquals(200, events.statusCode());
        BufferedReader reader =
            new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        assertEquals(0, awaitReservation(readers, reader, id, "PROCESSING"));

        // 保持旧连接打开，另发真实退出请求。此后推进订单，确认确实产生了可推送的新版本。
        http.post()
            .uri("/user/logout")
            .header("authorization", owner)
            .exchange()
            .expectStatus()
            .isOk();
        assertFalse(Boolean.TRUE.equals(redis.hasKey(RedisConstants.LOGIN_USER_KEY + owner)));
        handle(read().getFirst());
        assertEquals("SUCCESS", coordinator.queryReservationState(id));

        // 旧连接只能读到流结束。如果仍推送履约通知，或只停发却不释放连接，断言都会失败。
        Future<String> end = readers.submit(reader::readLine);
        assertNull(end.get(5, TimeUnit.SECONDS));
      }
    } finally {
      redis.delete(RedisConstants.LOGIN_USER_KEY + owner);
    }
  }

  @Test
  void disconnectedOwnerCanQueryFailureAndResubscribe() throws Exception {
    String owner = reservationToken(25103);
    try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        ExecutorService readers = Executors.newVirtualThreadPerTaskExecutor()) {
      user(25103);
      long id = ((Number) orders.seckillVoucher(SKU).getData()).longValue();
      UserHolder.removeUser();
      HttpResponse<InputStream> events = subscribe(client, owner, id);
      try (InputStream body = events.body()) {
        assertEquals(200, events.statusCode());
        BufferedReader reader =
            new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        assertEquals(0, awaitReservation(readers, reader, id, "PROCESSING"));
      }

      // 主动关闭连接后制造履约失败。走完重试、待复核和确认失败补偿，确保客户端确实错过了
      // 状态变化。断线期间不依赖推送留存，恢复网络时先用普通 HTTP 查询持久化结果。
      jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=?", SKU);
      MapRecord<String, Object, Object> pending = read().getFirst();
      for (int attempt = 0; attempt < 5; attempt++) {
        handle(pending);
      }
      assertEquals("REVIEW", coordinator.queryReservationState(id));
      assertTrue(coordinator.markReservationFailedAndCompensateRedis(id).getSuccess());
      String response =
          http.get()
              .uri("/voucher-order/requests/" + id)
              .header("authorization", owner)
              .exchange()
              .expectStatus()
              .isOk()
              .returnResult(String.class)
              .getResponseBody();
      JSONObject snapshot = JSONUtil.parseObj(response).getJSONObject("data");
      assertEquals(String.valueOf(id), snapshot.getStr("order_id"));
      assertEquals("FAILED", snapshot.getStr("state"));
      int version = snapshot.getInt("version");
      assertTrue(version > 0);

      // 重新订阅已经结束的订单，首帧应与补查结果一致，客户端据此丢弃重复或迟到的旧状态。
      HttpResponse<InputStream> resumed = subscribe(client, owner, id);
      try (InputStream body = resumed.body()) {
        assertEquals(200, resumed.statusCode());
        BufferedReader reader =
            new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        assertEquals(version, awaitReservation(readers, reader, id, "FAILED"));
      }
    } finally {
      redis.delete(RedisConstants.LOGIN_USER_KEY + owner);
    }
  }

  private String reservationToken(long userId) {
    // 临时令牌使用独立键和短有效期，测试结束再主动清理，避免与其他登录场景相互干扰。
    String token = UUID.randomUUID().toString();
    String key = RedisConstants.LOGIN_USER_KEY + token;
    redis.opsForHash().put(key, "id", String.valueOf(userId));
    redis.expire(key, Duration.ofMinutes(2));
    return token;
  }

  private HttpResponse<InputStream> subscribe(HttpClient client, String token, long id)
      throws Exception {
    String port = context.getEnvironment().getRequiredProperty("local.server.port");
    URI uri = URI.create("http://127.0.0.1:" + port + "/voucher-order/requests/" + id + "/events");
    HttpRequest request =
        HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(8))
            .header("authorization", token)
            .header("Accept", "text/event-stream")
            .GET()
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
  }

  private int awaitReservation(
      ExecutorService readers, BufferedReader reader, long id, String state) throws Exception {
    // 请求超时只能约束拿到响应头的过程。逐帧读取也要有上限，否则服务端漏发终态时测试会挂住。
    // 超时抛错后外层先关闭响应流，再关闭线程池和 HTTP 客户端，让阻塞的 readLine 得以退出。
    Future<Integer> frame =
        readers.submit(
            () -> {
              String event = "";
              String data = "";
              String line;
              while ((line = reader.readLine()) != null) {
                if (line.startsWith("event:")) {
                  event = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                  data += line.substring(5).trim();
                } else if (line.isEmpty()) {
                  // 收到空行才代表一帧完整事件。忽略心跳，允许履约途中出现已登记的处理中状态。
                  if ("reservation".equals(event)) {
                    JSONObject value = JSONUtil.parseObj(data);
                    assertEquals(String.valueOf(id), value.getStr("order_id"));
                    if (state.equals(value.getStr("state"))) {
                      assertTrue(value.get("version") instanceof Number);
                      return value.getInt("version");
                    }
                    assertEquals("SUCCESS", state);
                    assertEquals("PROCESSING", value.getStr("state"));
                  }
                  event = "";
                  data = "";
                }
              }
              throw new EOFException("连接已关闭，尚未收到预约状态 " + state);
            });
    return frame.get(10, TimeUnit.SECONDS);
  }

  @Test
  void wrongStreamTypeDoesNotPreDeductAndCodeIsConsumedOnlyOnce() {
    redis.delete("stream.orders");
    redis.opsForValue().set("stream.orders", "wrong-type");
    user(26001);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
    assertEquals("1", redis.opsForValue().get("seckill:stock:" + SKU));
    assertFalse(Boolean.TRUE.equals(redis.opsForSet().isMember("seckill:order:" + SKU, "26001")));
    redis.opsForValue().set("test:code", "731528");
    assertEquals(
        1L,
        redis.execute(
            RedisScripts.number("consume-code.lua"),
            Collections.singletonList("test:code"),
            "731528"));
    assertEquals(
        0L,
        redis.execute(
            RedisScripts.number("consume-code.lua"),
            Collections.singletonList("test:code"),
            "731528"));
  }

  @Test
  void coldCacheCoalescesConcurrentLoadsAndFencesStaleFill() throws Exception {
    CacheClient cache = new CacheClient(redis);
    ExecutorService workers = Executors.newFixedThreadPool(8);
    String prefix = "isolation:cache:";
    redis.delete(Arrays.asList(prefix + "1", prefix + "1:version"));
    AtomicInteger loads = new AtomicInteger();
    List<Future<Shop>> reads = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      reads.add(
          workers.submit(
              () ->
                  cache.queryWithMutex(
                      prefix,
                      1L,
                      Shop.class,
                      id -> {
                        loads.incrementAndGet();
                        try {
                          Thread.sleep(40);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                        return new Shop().setId(1L).setName("fresh");
                      },
                      1L,
                      TimeUnit.MINUTES)));
    }
    for (Future<Shop> read : reads) {
      assertEquals("fresh", read.get(5, TimeUnit.SECONDS).getName());
    }
    assertEquals(1, loads.get());
    cache.invalidate(prefix + "1");
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);

    Future<Shop> old =
        workers.submit(
            () ->
                cache.queryWithMutex(
                    prefix,
                    1L,
                    Shop.class,
                    id -> {
                      started.countDown();
                      try {
                        finish.await(5, TimeUnit.SECONDS);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      return new Shop().setId(1L).setName("old");
                    },
                    1L,
                    TimeUnit.MINUTES));
    assertTrue(started.await(3, TimeUnit.SECONDS));
    cache.invalidate(prefix + "1");
    finish.countDown();
    old.get(3, TimeUnit.SECONDS);
    assertNull(redis.opsForValue().get(prefix + "1"));
    cache.close();
    workers.shutdownNow();
  }

  @Test
  void twoLiveConsumersFulfilEachReservationOnce() throws Exception {
    jdbc.update("UPDATE tb_seckill_voucher SET stock=10 WHERE voucher_id=?", SKU);
    jdbc.update("UPDATE tb_seckill_activity SET total_stock=10 WHERE voucher_id=?", SKU);
    redis.opsForValue().set("seckill:stock:" + SKU, "10");
    SeckillServiceImpl first =
        new SeckillServiceImpl(
            redis,
            transactions,
            redisson,
            context.getBeanProvider(IVoucherOrderService.class),
            new SimpleMeterRegistry());
    SeckillServiceImpl second =
        new SeckillServiceImpl(
            redis,
            transactions,
            redisson,
            context.getBeanProvider(IVoucherOrderService.class),
            new SimpleMeterRegistry());
    for (SeckillServiceImpl worker : new SeckillServiceImpl[] {first, second}) {
      context.getAutowireCapableBeanFactory().autowireBean(worker);
      ReflectionTestUtils.setField(worker, "enabled", true);
      ReflectionTestUtils.setField(worker, "maxDeliveries", 5);
      ReflectionTestUtils.setField(worker, "idleMillis", 100L);
      worker.start();
    }
    try {
      for (int i = 0; i < 10; i++) {
        user(27000 + i);
        assertTrue(orders.seckillVoucher(SKU).getSuccess());
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
      long count = 0;

      while (System.nanoTime() < deadline) {
        count =
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU);
        if (count == 10) {
          break;
        }
        Thread.sleep(50);
      }
      assertEquals(10, count);
      assertEquals(
          0L,
          jdbc.queryForObject(
              "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
      assertEquals(
          10L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_seckill_reservation WHERE voucher_id=? AND state='SUCCESS'",
              Long.class,
              SKU));
    } finally {
      first.stop();
      second.stop();
    }
  }

  @Test
  void publishedActivityNeverAutoReopensAfterUnconsumedRedisDataLoss() {
    user(28001);
    Result accepted = orders.seckillVoucher(SKU);
    assertTrue(accepted.getSuccess());
    redis.delete(
        Arrays.asList(
            "seckill:stock:" + SKU,
            "seckill:order:" + SKU,
            "seckill:requests:" + SKU,
            "seckill:activity:" + SKU,
            "seckill:request:" + accepted.getData(),
            "stream.orders"));
    coordinator.start(); // Simulate a restart before the request ever reaches MySQL.
    assertFalse(Boolean.TRUE.equals(redis.hasKey("seckill:stock:" + SKU)));
    assertFalse(coordinator.publishActivity(SKU).getSuccess());
    user(28002);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
  }

  @Test
  void nearbySearchUsesDatabasePaginationAndStableOrdering() {
    ShopSearchDTO query = new ShopSearchDTO();
    query.setTypeId(1L);
    // 演示库的浮灯里商圈，附近有多家餐馆，可同时检查分页上限和距离排序。
    query.setX(120.158);
    query.setY(30.252);
    query.setSort("distance");
    query.setPage(1);
    query.setSize(2);
    Result result = shops.searchShops(query);
    assertTrue(result.getSuccess());
    @SuppressWarnings("unchecked")
    List<Shop> page = (List<Shop>) result.getData();
    assertEquals(2, page.size());
    assertTrue(result.getTotal() > page.size());
    assertTrue(page.get(0).getDistance() <= page.get(1).getDistance());
    redis.delete(RedisConstants.SHOP_GEO_KEY + "1");
    Result defaultPage = shops.queryShopByType(1, 1, query.getX(), query.getY());
    assertTrue(defaultPage.getSuccess());
    @SuppressWarnings("unchecked")
    List<Shop> defaults = (List<Shop>) defaultPage.getData();
    assertFalse(defaults.isEmpty());
    assertTrue(defaults.size() <= SystemConstants.DEFAULT_PAGE_SIZE);
  }

  @Test
  void defaultFrontendImagePathsAndLegacyDeleteKeepOwnershipChecks() throws Exception {
    Path directory = Files.createTempDirectory("citylens-images-");
    Object original = ReflectionTestUtils.getField(media, "uploadDir");
    Object storageOriginal = ReflectionTestUtils.getField(mediaStorage, "uploadDir");
    ReflectionTestUtils.setField(media, "uploadDir", directory.toString());
    ReflectionTestUtils.setField(mediaStorage, "uploadDir", directory.toString());
    try {
      user(1010);
      byte[] png = {(byte) 137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 0};
      String path =
          (String)
              uploads
                  .uploadImage(new MockMultipartFile("file", "default.png", "image/png", png))
                  .getData();
      String frontendPath = "/imgs" + path;
      user(1012);
      assertFalse(
          blogs
              .saveBlog(
                  new Blog()
                      .setShopId(1L)
                      .setTitle("other owner")
                      .setContent("test")
                      .setImages(frontendPath))
              .getSuccess());
      user(1010);
      assertTrue(
          blogs
              .saveBlog(
                  new Blog()
                      .setShopId(1L)
                      .setTitle("default frontend")
                      .setContent("test")
                      .setImages(frontendPath))
              .getSuccess());
      assertFalse(uploads.deleteBlogImgLegacy(frontendPath).getSuccess());
      String unused =
          (String)
              uploads
                  .uploadImage(new MockMultipartFile("file", "unused.png", "image/png", png))
                  .getData();
      redis.opsForHash().put("login:token:default-ui-owner", "id", "1010");
      // 沿用前端历史路径和登录头。新客户端先核对 HTTP 成功，再读取正文核对删除的业务结果。
      String response =
          http.get()
              .uri("/upload/blog/delete?name=/imgs" + unused)
              .header("authorization", "default-ui-owner")
              .exchange()
              .expectStatus()
              .isOk()
              .returnResult(String.class)
              .getResponseBody();
      assertTrue(JSONUtil.parseObj(response).getBool("success"));
      outbox.relayOutboxBatch();
      assertFalse(Files.exists(directory.resolve(unused.substring(1))));
    } finally {
      ReflectionTestUtils.setField(media, "uploadDir", original);
      ReflectionTestUtils.setField(mediaStorage, "uploadDir", storageOriginal);
      try (Stream<Path> paths = Files.walk(directory)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  @Test
  void fulfillmentRejectsDifferentOwnerEvenWhenCalledWithoutTheStreamParser() {
    // 模拟已登记预约后从另一入口交接订单。只核对订单号会错误地给其他人发券，
    // 并把真正买家的预约标成成功。拒绝后原消息仍应能正常完成。
    user(29101);
    long id = ((Number) orders.seckillVoucher(SKU).getData()).longValue();
    MapRecord<String, Object, Object> record = read().get(0);
    ReflectionTestUtils.invokeMethod(
        coordinator,
        "registerAndValidateReservation",
        new VoucherOrder().setId(id).setUserId(29101L).setVoucherId(SKU));
    VoucherOrder wrong = new VoucherOrder().setId(id).setUserId(29102L).setVoucherId(SKU);
    assertThrows(IllegalStateException.class, () -> orders.persistSeckill(wrong));
    assertEquals("PROCESSING", coordinator.queryReservationState(id));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, SKU));
    handle(record);
    assertEquals(
        29101L,
        jdbc.queryForObject("SELECT user_id FROM tb_voucher_order WHERE id=?", Long.class, id));
  }

  @Test
  void conflictingMessageCannotPoisonTheRealReservation() {
    user(29001);
    Result accepted = orders.seckillVoucher(SKU);
    long id = ((Number) accepted.getData()).longValue();
    MapRecord<String, Object, Object> original = read().get(0);
    ReflectionTestUtils.invokeMethod(
        coordinator,
        "registerAndValidateReservation",
        new VoucherOrder().setId(id).setUserId(29001L).setVoucherId(SKU));
    Map<Object, Object> wrong = new HashMap<>(original.getValue());
    wrong.put("userId", "29002");
    redis.opsForStream().add(SeckillServiceImpl.STREAM, wrong);
    MapRecord<String, Object, Object> conflict = read().get(0);
    for (int attempt = 0; attempt < 6; attempt++) {
      handle(conflict);
    }
    assertEquals("PROCESSING", coordinator.queryReservationState(id));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT attempts FROM tb_seckill_reservation WHERE order_id=?", Integer.class, id));
    assertEquals("PROCESSING", redis.opsForHash().get("seckill:request:" + id, "state"));
    assertEquals(
        1L, jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_dead_letter", Long.class));
    handle(original);
    assertEquals("SUCCESS", coordinator.queryReservationState(id));
    assertEquals(29001L, orders.getById(id).getUserId());
  }

  @Test
  void statusCacheFailureAfterCommitCannotDowngradeSuccess() {
    user(30001);
    Result accepted = orders.seckillVoucher(SKU);
    long id = ((Number) accepted.getData()).longValue();
    MapRecord<String, Object, Object> original = read().get(0);
    ReflectionTestUtils.invokeMethod(
        coordinator,
        "registerAndValidateReservation",
        new VoucherOrder().setId(id).setUserId(30001L).setVoucherId(SKU));
    jdbc.update("UPDATE tb_seckill_reservation SET attempts=5 WHERE order_id=?", id);
    String key = "seckill:request:" + id;
    redis.delete(key);
    redis.opsForValue().set(key, "simulate status cache failure");
    assertThrows(RuntimeException.class, () -> handle(original));
    assertEquals("SUCCESS", coordinator.queryReservationState(id));
    assertEquals(
        0L, jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_dead_letter", Long.class));
    assertEquals(
        1L,
        redis
            .opsForStream()
            .pending(SeckillServiceImpl.STREAM, SeckillServiceImpl.GROUP)
            .getTotalPendingMessages());
    redis.delete(key);
    handle(original);
    assertEquals("SUCCESS", redis.opsForHash().get(key, "state"));
    assertEquals(
        0L,
        redis
            .opsForStream()
            .pending(SeckillServiceImpl.STREAM, SeckillServiceImpl.GROUP)
            .getTotalPendingMessages());
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
  }

  @Test
  void pendingCursorReachesOldTailBehindFiftyYoungEntries() {
    for (int i = 0; i < 50; i++) {
      redis
          .opsForStream()
          .add(SeckillServiceImpl.STREAM, Collections.singletonMap("sentinel", "young-" + i));
    }
    user(31001);
    Result accepted = orders.seckillVoucher(SKU);
    List<MapRecord<String, Object, Object>> abandoned = read();
    assertEquals(51, abandoned.size());
    String tail = abandoned.get(50).getId().getValue();
    redis.execute(
        (RedisCallback<Object>)
            connection ->
                connection.execute(
                    "XCLAIM",
                    SeckillServiceImpl.STREAM.getBytes(),
                    SeckillServiceImpl.GROUP.getBytes(),
                    "abandoned".getBytes(),
                    "0".getBytes(),
                    tail.getBytes(),
                    "IDLE".getBytes(),
                    "120000".getBytes()));
    ReflectionTestUtils.invokeMethod(coordinator, "reclaimPending");
    assertEquals(
        51L,
        redis
            .opsForStream()
            .pending(SeckillServiceImpl.STREAM, SeckillServiceImpl.GROUP)
            .getTotalPendingMessages());
    ReflectionTestUtils.invokeMethod(coordinator, "reclaimPending");
    assertEquals(
        "SUCCESS", coordinator.queryReservationState(((Number) accepted.getData()).longValue()));
    assertEquals(
        50L,
        redis
            .opsForStream()
            .pending(SeckillServiceImpl.STREAM, SeckillServiceImpl.GROUP)
            .getTotalPendingMessages());
  }

  @Test
  void imageDeletionWaitsForPublicationAndCannotDeleteTheCommittedReference() throws Exception {
    String path = "/blogs/0/0/" + UUID.randomUUID() + ".png";
    jdbc.update("INSERT INTO tb_media_owner(path,user_id) VALUES(?,1010)", path);
    ExecutorService workers = Executors.newFixedThreadPool(2);
    CountDownLatch saved = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);
    CountDownLatch deleting = new CountDownLatch(1);

    try {
      Future<Result> publication =
          workers.submit(
              () -> {
                user(1010);
                try {
                  return transactions.execute(
                      tx -> {
                        Result result =
                            blogs.saveBlog(
                                new Blog()
                                    .setShopId(1L)
                                    .setTitle("media race")
                                    .setContent("test")
                                    .setImages("/imgs" + path));
                        saved.countDown();
                        try {
                          if (!commit.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("commit timeout");
                          }
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(e);
                        }
                        return result;
                      });
                } finally {
                  UserHolder.removeUser();
                }
              });
      assertTrue(saved.await(3, TimeUnit.SECONDS));
      Future<Result> deletion =
          workers.submit(
              () -> {
                deleting.countDown();
                return media.delete(path, 1010);
              });
      assertTrue(deleting.await(1, TimeUnit.SECONDS));
      assertThrows(TimeoutException.class, () -> deletion.get(200, TimeUnit.MILLISECONDS));
      commit.countDown();
      assertTrue(publication.get(3, TimeUnit.SECONDS).getSuccess());
      assertFalse(deletion.get(3, TimeUnit.SECONDS).getSuccess());
      assertEquals(
          "ACTIVE",
          jdbc.queryForObject("SELECT state FROM tb_media_owner WHERE path=?", String.class, path));
      assertEquals(
          1L,
          jdbc.queryForObject("SELECT COUNT(*) FROM tb_blog_media WHERE path=?", Long.class, path));
    } finally {
      commit.countDown();
      workers.shutdownNow();
    }
  }

  @Test
  void failedFileDeletionIsDurableAndBlocksReuseUntilIdempotentRetryCompletes() throws Exception {
    Path directory = Files.createTempDirectory("citylens-media-retry-");
    Object original = ReflectionTestUtils.getField(mediaStorage, "uploadDir");
    ReflectionTestUtils.setField(mediaStorage, "uploadDir", directory.toString());
    String path = "/blogs/0/0/" + UUID.randomUUID() + ".png";
    Path file = directory.resolve(path.substring(1));
    try {
      Files.createDirectories(
          file); // Simulate an invalid storage entry which cannot be removed as a file.
      jdbc.update("INSERT INTO tb_media_owner(path,user_id) VALUES(?,1010)", path);
      assertTrue(media.delete("/imgs" + path, 1010).getSuccess());
      assertTrue(media.delete(path, 1010).getSuccess());
      assertFalse(media.delete(path, 1012).getSuccess());
      outbox.relayOutboxBatch();
      assertEquals(
          "DELETING",
          jdbc.queryForObject("SELECT state FROM tb_media_owner WHERE path=?", String.class, path));
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT attempts FROM tb_business_outbox WHERE resource_path=?",
              Integer.class,
              path));
      user(1010);
      assertFalse(
          blogs
              .saveBlog(
                  new Blog()
                      .setShopId(1L)
                      .setTitle("deleted reference")
                      .setContent("test")
                      .setImages("/imgs" + path))
              .getSuccess());
      Files.delete(file);
      jdbc.update(
          "UPDATE tb_business_outbox SET next_attempt_at=NOW() WHERE resource_path=?", path);
      outbox.relayOutboxBatch();
      assertEquals(
          "DELETED",
          jdbc.queryForObject("SELECT state FROM tb_media_owner WHERE path=?", String.class, path));
      jdbc.update(
          "UPDATE tb_business_outbox SET state='PENDING',next_attempt_at=NOW() "
              + "WHERE resource_path=?",
          path);
      outbox.relayOutboxBatch();
      assertEquals(
          "DONE",
          jdbc.queryForObject(
              "SELECT state FROM tb_business_outbox WHERE resource_path=?", String.class, path));
      assertTrue(media.delete(path, 1010).getSuccess());
      assertEquals(
          1L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_business_outbox WHERE resource_path=?", Long.class, path));
    } finally {
      ReflectionTestUtils.setField(mediaStorage, "uploadDir", original);
      try (Stream<Path> paths = Files.walk(directory)) {
        for (Path entry : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
          Files.deleteIfExists(entry);
        }
      }
    }
  }

  @Test
  void mediaMigrationPreservesPreviouslyPublishedOwnedImages() throws Exception {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    String schema = "citylens_media_upgrade_test_" + Long.toHexString(System.nanoTime());
    jdbc.execute("CREATE DATABASE " + schema);
    try {
      DriverManagerDataSource source =
          new DriverManagerDataSource(
              datasourceProperties.getUrl().replace("citylens_optimization_test", schema),
              datasourceProperties.getUsername(),
              datasourceProperties.getPassword());
      try (Connection connection = source.getConnection()) {
        ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/citylens.sql"));
      }
      Flyway.configure()
          .dataSource(source)
          .baselineOnMigrate(true)
          .baselineVersion("0")
          .target("3")
          .load()
          .migrate();
      JdbcTemplate before = new JdbcTemplate(source);
      String first = "/blogs/0/0/" + UUID.randomUUID() + ".png";
      String second = "/blogs/1/1/" + UUID.randomUUID() + ".jpg";

      before.update(
          "INSERT INTO tb_media_owner(path,user_id) VALUES(?,1010),(?,1010)", first, second);
      before.update(
          "INSERT INTO tb_blog(id,shop_id,user_id,title,content,images) "
              + "VALUES(990001,1,1010,'upgrade','test',?)",
          "/imgs" + first + "," + second + ",/imgs" + first + ",/imgs/blogs/legacy.jpg");
      Flyway.configure()
          .dataSource(source)
          .baselineOnMigrate(true)
          .baselineVersion("0")
          .load()
          .migrate();
      assertEquals(
          2L,
          before.queryForObject(
              "SELECT COUNT(*) FROM tb_blog_media WHERE blog_id=990001", Long.class));
      assertEquals(
          "ACTIVE",
          before.queryForObject(
              "SELECT state FROM tb_media_owner WHERE path=?", String.class, first));
      assertEquals(
          1L,
          before.queryForObject(
              "SELECT COUNT(*) FROM tb_blog_media WHERE blog_id=990001 AND path=?",
              Long.class,
              first));
    } finally {
      jdbc.execute("DROP DATABASE " + schema);
    }
  }
}
