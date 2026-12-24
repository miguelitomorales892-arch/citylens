package com.citylens.agent.notes;

import com.citylens.agent.client.NoteClient;
import com.citylens.agent.notes.NoteEvents.Event;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.File;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 单站、单线程、低峰按需运行。不占原站的投影线程，不注册健康依赖。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
class NoteSyncJob {
  private final NoteRegistry registry;
  private final NoteClient client;
  private final MeterRegistry metrics;
  private final String brokers;
  private final boolean enabled;
  private final long delay;
  private ScheduledExecutorService worker;
  private String lastFailure;

  NoteSyncJob(
      NoteRegistry registry,
      NoteClient client,
      MeterRegistry metrics,
      @Value("${CITYLENS_KAFKA_SERVERS:kafka:9092}") String brokers,
      @Value("${citylens.agent.note-sync-enabled:false}") boolean enabled,
      @Value("${citylens.agent.note-sync-delay-ms:30000}") long delay) {
    this.registry = registry;
    this.client = client;
    this.metrics = metrics;
    this.brokers = brokers;
    this.enabled = enabled;
    this.delay = Math.max(1500, delay);
  }

  @PostConstruct
  void start() {
    if (enabled) {
      worker =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().daemon().name("citylens-note-sync").factory());
      worker.scheduleWithFixedDelay(this::tick, delay, delay, TimeUnit.MILLISECONDS);
    }
  }

  private boolean budget() {
    if (new File(".").getUsableSpace() < 512L * 1024 * 1024) {
      return false;
    }
    return metrics.find("http.server.requests").timers().stream()
        .filter(
            t -> {
              String uri = t.getId().getTag("uri");
              return uri != null && (uri.startsWith("/blog") || uri.startsWith("/shop"));
            })
        .noneMatch(t -> t.max(TimeUnit.MILLISECONDS) > 2000);
  }

  void tick() {
    String stage = "scan";
    try {
      if (!budget()) {
        metrics.counter("citylens.notes.sync", "result", "paused").increment();
        return;
      }
      var work = registry.prepare();
      if (work == null || work.events().isEmpty()) {
        return;
      }
      stage = "broker";
      try (NoteEvents events = NoteEvents.open(brokers)) {
        events.publish(work.events());
        stage = "consume";
        events.consume(
            work.limit(),
            batch -> {
              // 仅本次获准重试的事件可交付。其他未完成事件仍在本地待办，退避不被重复消息绕过。
              var allowed = batch.stream().filter(work.events()::contains).toList();
              return allowed.isEmpty() || handle(allowed);
            });
        lastFailure = null;
      }
    } catch (RuntimeException unavailable) {
      // 不记录异常正文、SQL、消息或授权。已保留待办，重试仍需从源端重新读取。
      metrics.counter("citylens.notes.sync", "result", "deferred").increment();
      String reason = stage + "/" + unavailable.getClass().getSimpleName();
      if (!reason.equals(lastFailure)) {
        System.getLogger(NoteSyncJob.class.getName())
            .log(System.Logger.Level.WARNING, "Note sync deferred {0}", reason);
        lastFailure = reason;
      }
    }
  }

  boolean handle(List<Event> events) {
    var notes = registry.delivery(events);
    if (notes.isEmpty()) {
      return true;
    }
    client.index(notes);
    return registry.confirm(events, notes);
  }

  @PreDestroy
  void stop() {
    if (worker != null) {
      worker.shutdownNow();
    }
  }
}
