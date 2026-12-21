package com.citylens.service.impl;

import com.citylens.mapper.InboxMapper;
import com.citylens.service.IInboxStreamService;
import com.citylens.utils.RedisConstants;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.context.Lifecycle;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 使用的短连接周期和心跳策略。每个页面单独保存游标，实例间共享 MySQL 记录。 */
@Service
@RequiredArgsConstructor
public class InboxStreamServiceImpl implements IInboxStreamService {
  private final InboxMapper inbox;
  private final StringRedisTemplate redis;
  private final Set<Channel> channels = new HashSet<>();
  private final ScheduledThreadPoolExecutor pool =
      new ScheduledThreadPoolExecutor(
          3, Thread.ofPlatform().daemon().name("inbox-sse-", 0).factory());

  @Override
  public SseEmitter subscribe(long recipient, String token, Long after) {
    // 首次订阅先取水位。之后送达的消息有更大的编号，即便用户切换到其他实例也能继续读取。
    Channel channel =
        new Channel(recipient, token, after == null ? inbox.latest(recipient) : after);
    synchronized (channels) {
      if (pool.isShutdown() || channels.size() >= 128) {
        throw new RejectedExecutionException();
      }
      pool.setRemoveOnCancelPolicy(true);
      channels.add(channel);
      channel.task = pool.scheduleWithFixedDelay(channel::poll, 0, 1, TimeUnit.SECONDS);
    }
    return channel.emitter;
  }

  @EventListener(ContextClosedEvent.class)
  @PreDestroy
  public void stop() {
    List<Channel> remain;
    synchronized (channels) {
      pool.shutdown();
      remain = List.copyOf(channels);
    }
    remain.forEach(c -> c.close(true));
    // 取消周期任务并不表示已经进入 MySQL 查询的线程停止了。让本轮先退出，
    // 再把控制权交还给 Spring 关闭 Redis 连接池，防止关闭时出现迟到的读请求。
    try {
      if (!pool.awaitTermination(3, TimeUnit.SECONDS)) {
        pool.shutdownNow();
      }
    } catch (InterruptedException interrupted) {
      pool.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  private final class Channel {
    private final SseEmitter emitter = new SseEmitter(60000L);
    private final String session;
    private final long recipient;
    private long cursor;
    private long lastWrite;
    private ScheduledFuture<?> task;
    private volatile boolean closed;

    Channel(long recipient, String token, long cursor) {
      this.recipient = recipient;
      this.cursor = cursor;
      this.session = RedisConstants.LOGIN_USER_KEY + token;
      emitter.onCompletion(() -> close(false));
      emitter.onTimeout(() -> close(true));
      emitter.onError(error -> close(false));
    }

    private boolean authenticated() {
      // 容器暂停时连接工厂可能先于业务调度器停止。此时无法验证会话，直接停止推送。
      if (redis.getConnectionFactory() instanceof Lifecycle factory && !factory.isRunning()) {
        return false;
      }
      // 后台线程没有请求的 ThreadLocal。每轮按原令牌重新核对用户，心跳不能给闲置登录续期。
      return !closed && Long.toString(recipient).equals(redis.opsForHash().get(session, "id"));
    }

    private void poll() {
      try {
        if (!authenticated()) {
          close(true);
          return;
        }
        if (lastWrite == 0) {
          emitter.send(
              SseEmitter.event()
                  .name("ready")
                  .id(Long.toString(cursor))
                  .data(Map.of("unread", inbox.unread(recipient)), MediaType.APPLICATION_JSON));
          lastWrite = System.nanoTime();
        }
        for (Map<String, Object> row : inbox.page(recipient, "", 0, cursor)) {
          // 补读多条时可能发生退出或换号，写出下一条前再次检查。成功写出后才推进游标。
          if (!authenticated()) {
            close(true);
            return;
          }
          long next = ((Number) row.get("id")).longValue();
          emitter.send(
              SseEmitter.event()
                  .name("inbox")
                  .id(Long.toString(next))
                  .data(row, MediaType.APPLICATION_JSON));
          cursor = next;
          lastWrite = System.nanoTime();
        }
        if (System.nanoTime() - lastWrite >= TimeUnit.SECONDS.toNanos(10)) {
          emitter.send(SseEmitter.event().comment("heartbeat"));
          lastWrite = System.nanoTime();
        }
      } catch (IOException disconnected) {
        close(false);
      } catch (RuntimeException unavailable) {
        // 数据库或令牌存储不可用时结束本轮，页面可按已收到的编号重连。禁止将会话信息写入日志。
        close(true);
      }
    }

    private void close(boolean complete) {
      synchronized (channels) {
        if (!channels.remove(this)) {
          return;
        }
        closed = true;
        task.cancel(false);
      }
      if (complete) {
        emitter.complete();
      }
    }
  }
}
