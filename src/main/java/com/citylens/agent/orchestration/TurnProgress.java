package com.citylens.agent.orchestration;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.session.TurnStore;
import com.citylens.agent.session.TurnStore.Login;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 本机短轮次的可选提示。跨实例只用原 POST / 本人回查，不持久化进度或答案。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class TurnProgress {
  private static final int MAX_STREAMS = 4;
  private final TurnStore store;
  private final boolean enabled;
  private final LongFunction<SseEmitter> factory;
  private final Map<String, Flight> turns = new ConcurrentHashMap<>();
  private final Map<String, Stream> streams = new HashMap<>();
  private final ThreadPoolExecutor writers =
      new ThreadPoolExecutor(
          0,
          MAX_STREAMS,
          15,
          TimeUnit.SECONDS,
          new SynchronousQueue<>(),
          Thread.ofPlatform().daemon().name("agent-progress-", 0).factory());

  @Autowired
  public TurnProgress(
      TurnStore store,
      MeterRegistry meters,
      @Value("${citylens.agent.progress-enabled:true}") boolean enabled) {
    this(store, meters, enabled, SseEmitter::new);
  }

  TurnProgress(
      TurnStore store, MeterRegistry meters, boolean enabled, LongFunction<SseEmitter> factory) {
    this.store = store;
    this.enabled = enabled;
    this.factory = factory;
    meters.gauge("citylens.agent.progress.active", this, TurnProgress::active);
  }

  enum Stage {
    PLANNING,
    SEARCHING,
    CANDIDATES,
    CHECKING_VOUCHERS,
    CHECKING_NOTES,
    DONE,
    DEGRADED,
    INVALIDATED;

    boolean terminal() {
      return this == DONE || this == DEGRADED || this == INVALIDATED;
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record Event(String clientTurnId, long sequence, Stage stage, Integer count) {}

  @FunctionalInterface
  interface Sink {
    Sink NONE = (stage, count) -> {};

    void publish(Stage stage, Integer count);
  }

  /** 只有获得 execute 的 POST 能登记，原请求过滤器已限制其在途数量。 */
  Flight start(String id, String attempt, String session, long version, long start) {
    Flight turn = new Flight(id, attempt, session, version, start + TimeUnit.SECONDS.toNanos(8));
    if (enabled) {
      turns.put(id, turn);
    }
    return turn;
  }

  void invalidate(String session, long version) {
    for (Flight turn : turns.values()) {
      if (turn.session.equals(session) && turn.version < version) {
        turn.finish(Stage.INVALIDATED);
      }
    }
  }

  final class Flight implements Sink {
    private final String id;
    private final String attempt;
    private final String session;
    private final long version;
    private final long deadline;
    private Event latest;

    Flight(String id, String attempt, String session, long version, long deadline) {
      this.id = id;
      this.attempt = attempt;
      this.session = session;
      this.version = version;
      this.deadline = deadline;
    }

    long remaining() {
      return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    }

    @Override
    public synchronized void publish(Stage stage, Integer count) {
      if (!enabled || (latest != null && latest.stage().terminal())) {
        return;
      }
      latest = new Event(id, latest == null ? 1 : latest.sequence() + 1, stage, count);
      notifyAll();
    }

    void finish(Stage stage) {
      turns.remove(id, this);
      publish(stage, null);
    }
  }

  public boolean enabled() {
    return enabled;
  }

  public SseEmitter subscribe(Login login, String id) {
    if (!enabled) {
      return null;
    }
    Flight turn = turns.get(id);
    if (turn == null
        || turn.remaining() <= 0
        || !store.canStream(login, id, turn.attempt, false)) {
      throw new TurnFailure(404);
    }
    synchronized (streams) {
      long ms = turn.remaining();
      if (ms <= 0 || turns.get(id) != turn) {
        throw new TurnFailure(404);
      }
      if (streams.size() >= MAX_STREAMS || streams.containsKey(login.user())) {
        throw new TurnFailure(429);
      }
      Stream stream = new Stream(login, turn, factory.apply(ms));
      streams.put(login.user(), stream);
      try {
        writers.execute(stream);
      } catch (RejectedExecutionException busy) {
        streams.remove(login.user(), stream);
        throw new TurnFailure(429);
      }
      return stream.emitter;
    }
  }

  int active() {
    synchronized (streams) {
      return streams.size();
    }
  }

  @PreDestroy
  void shutdown() {
    turns.values().forEach(turn -> turn.finish(Stage.INVALIDATED));
    writers.shutdownNow();
  }

  /** 一个连接至多一个写者。只等进度通知，空闲注释用于发现断流，不查库。 */
  private final class Stream implements Runnable {
    private final Login login;
    private final Flight turn;
    private final SseEmitter emitter;
    private volatile boolean stopped;

    Stream(Login login, Flight turn, SseEmitter emitter) {
      this.login = login;
      this.turn = turn;
      this.emitter = emitter;
      emitter.onCompletion(this::stop);
      emitter.onError(error -> stop());
      emitter.onTimeout(this::stop);
    }

    private void stop() {
      stopped = true;
      synchronized (turn) {
        turn.notifyAll();
      }
      synchronized (streams) {
        streams.remove(login.user(), this);
      }
    }

    @Override
    public void run() {
      try {
        drain();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (IOException | RuntimeException unavailable) {
        // 客户端离开、鉴权异常或写入失败仅结束订阅，不向日志传递令牌或异常正文。
      } finally {
        stop();
        emitter.complete();
      }
    }

    private void drain() throws IOException, InterruptedException {
      long sent = 0;
      while (!stopped) {
        Event event;
        synchronized (turn) {
          long left = turn.remaining();
          if (left <= 0 || stopped) {
            return;
          }
          if (turn.latest == null || turn.latest.sequence() <= sent) {
            turn.wait(Math.min(1000, left));
          }
          event = turn.latest;
        }
        if (stopped || turn.remaining() <= 0) {
          return;
        }
        if (event == null || event.sequence() <= sent) {
          emitter.send(SseEmitter.event().comment("keepalive"));
          continue;
        }
        // 只有待发送的事件才复核。网络与 Redis 均不在业务线程或进度锁内。
        if (event.stage() == Stage.INVALIDATED
            || !store.canStream(login, turn.id, turn.attempt, event.stage().terminal())) {
          return;
        }
        synchronized (turn) {
          if (event != turn.latest) {
            continue;
          }
        }
        if (stopped || turn.remaining() <= 0) {
          return;
        }
        sent = event.sequence();
        emitter.send(SseEmitter.event().name("progress").id(Long.toString(sent)).data(event));
        if (event.stage().terminal()) {
          return;
        }
      }
    }
  }
}
