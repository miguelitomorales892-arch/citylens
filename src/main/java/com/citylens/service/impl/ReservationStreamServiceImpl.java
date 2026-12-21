package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.enums.ReservationState;
import com.citylens.service.IReservationStreamService;
import com.citylens.service.ISeckillService;
import com.citylens.utils.RedisConstants;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.Lifecycle;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 用现有的本人查询接口提供快照，断线后换一台实例也能从当前状态继续。 */
@Slf4j
@Service
public class ReservationStreamServiceImpl implements IReservationStreamService {
  private static final int MAX_CONNECTIONS = 128;
  private static final Duration TIMEOUT = Duration.ofSeconds(60);
  private static final Duration HEARTBEAT = Duration.ofSeconds(10);

  private final ISeckillService reservations;
  private final StringRedisTemplate redis;
  private final Set<Subscription> connections = new HashSet<>();
  private final ScheduledThreadPoolExecutor scheduler =
      new ScheduledThreadPoolExecutor(
          2, Thread.ofPlatform().daemon().name("reservation-sse-", 0).factory());

  public ReservationStreamServiceImpl(ISeckillService reservations, StringRedisTemplate redis) {
    this.reservations = reservations;
    this.redis = redis;
    // 每条连接最多一个周期任务，取消后立即移出队列，避免已断开的连接继续占用内存。
    scheduler.setRemoveOnCancelPolicy(true);
  }

  @Override
  public SseEmitter subscribe(long orderId, long userId, String token) {
    if (token == null || token.isBlank()) {
      return null;
    }
    // 先校验归属再返回流，避免异步响应已经写出 200 后才发现越权。
    Map<?, ?> initial = snapshot(orderId, userId);
    if (initial == null) {
      return null;
    }
    synchronized (connections) {
      // 注册、限额判断和服务关闭共用一个锁。锁内不访问数据库或网络。
      if (scheduler.isShutdown() || connections.size() >= MAX_CONNECTIONS) {
        throw new RejectedExecutionException("秒杀进度订阅繁忙，请稍后查询");
      }
      Subscription stream = new Subscription(orderId, userId, token, initial);
      // 同一个周期任务不会并行执行。首次直接发送已查询的快照，之后从上次执行结束起等一秒。
      stream.task = scheduler.scheduleWithFixedDelay(stream::poll, 0, 1, TimeUnit.SECONDS);
      connections.add(stream);
      return stream.emitter;
    }
  }

  private Map<?, ?> snapshot(long orderId, long userId) {
    Result<?> result = reservations.queryReservationStatus(orderId, userId);
    return Boolean.TRUE.equals(result.getSuccess()) && result.getData() instanceof Map<?, ?> data
        ? data
        : null;
  }

  // 在 Spring 停止 Redis 和 Web 服务前主动结束订阅，避免关闭期间仍在查询订单。
  // 直接销毁 Bean 时也要释放资源，重复关闭由连接集合去重。
  @EventListener(ContextClosedEvent.class)
  @PreDestroy
  void shutdown() {
    List<Subscription> remaining;
    synchronized (connections) {
      scheduler.shutdown();
      remaining = List.copyOf(connections);
    }
    remaining.forEach(stream -> stream.close(true));
    // 取消周期任务并不表示已经进入 MySQL 查询的线程停止了。让本轮先退出，
    // 再把控制权交还给 Spring 关闭 Redis 连接池，防止关闭时出现迟到的读请求。
    try {
      if (!scheduler.awaitTermination(3, TimeUnit.SECONDS)) {
        scheduler.shutdownNow();
      }
    } catch (InterruptedException interrupted) {
      scheduler.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  private final class Subscription {
    private final long orderId;
    private final long userId;
    private final String sessionKey;
    private final SseEmitter emitter = new SseEmitter(TIMEOUT.toMillis());
    private final long opened = System.nanoTime();
    private long lastWrite = opened;
    private long lastVersion = -1;
    private Map<?, ?> initial;
    private ScheduledFuture<?> task;

    Subscription(long orderId, long userId, String token, Map<?, ?> initial) {
      this.orderId = orderId;
      // 后台调度线程没有请求线程的 UserHolder。每次查询都传入首次认证的用户 ID。
      this.userId = userId;
      this.sessionKey = RedisConstants.LOGIN_USER_KEY + token;
      this.initial = initial;
      emitter.onCompletion(() -> close(false));
      emitter.onError(error -> close(false));
      emitter.onTimeout(() -> close(true));
    }

    void poll() {
      try {
        // Spring 切换测试上下文时可能先暂停连接工厂，未必会触发容器关闭事件。
        // 确认依赖可用后才读快照，否则直接结束流，由仍在线的页面重新发起订阅。
        if (redis.getConnectionFactory() instanceof Lifecycle factory && !factory.isRunning()) {
          close(true);
          return;
        }
        // 即便浏览器断网未收到正常的关闭回调，也限制单次订阅的存活时间。
        if (System.nanoTime() - opened >= TIMEOUT.toNanos()) {
          close(true);
          return;
        }
        Map<?, ?> state = initial != null ? initial : snapshot(orderId, userId);
        initial = null;
        // 登录拦截器只在建立连接时运行。查询状态期间用户也可能退出，
        // 因此每轮在写出前复核该令牌绑定的用户，首帧、心跳和没有新版本的轮次也一样。
        // HGET 不续期，不能因为页面一直开着就让已过期或已退出的会话继续接收私人订单。
        if (state == null
            || !Long.toString(userId).equals(redis.opsForHash().get(sessionKey, "id"))) {
          close(true);
          return;
        }
        // Redis 受理阶段版本为 0，首帧也应送达。较旧的快照不能覆盖已经显示的结果。
        long version = Long.parseLong(String.valueOf(state.get("version")));
        if (version > lastVersion) {
          emitter.send(
              SseEmitter.event()
                  .name("reservation")
                  .id(Long.toString(version))
                  .data(state, MediaType.APPLICATION_JSON));
          lastVersion = version;
          lastWrite = System.nanoTime();
          String current = String.valueOf(state.get("state"));
          // SUCCESS 表示履约落库，支付结果另查订单。REVIEW 仍可能重试，继续等待新版本。
          if (ReservationState.SUCCESS.matches(current)
              || ReservationState.FAILED.matches(current)) {
            close(true);
          }
        } else if (System.nanoTime() - lastWrite >= HEARTBEAT.toNanos()) {
          // SSE 注释帧只探测连接，不触发业务事件，也不改变版本号。
          emitter.send(SseEmitter.event().comment("heartbeat"));
          lastWrite = System.nanoTime();
        }
      } catch (IOException disconnected) {
        // 写入失败时容器会分派错误回调，不再重复写响应。
        close(false);
      } catch (RuntimeException failure) {
        // 暂时查不到数据不能伪造履约失败。结束本次流，让页面通过查询或重连恢复。
        log.warn("秒杀进度推送中断，订单号 {}", orderId, failure);
        close(true);
      }
    }

    void close(boolean complete) {
      synchronized (connections) {
        // 超时、主动结束与断开回调可能重叠。只有第一次移除成功的一方负责回收。
        if (!connections.remove(this)) {
          return;
        }
        task.cancel(false);
      }
      if (complete) {
        emitter.complete();
      }
    }
  }
}
