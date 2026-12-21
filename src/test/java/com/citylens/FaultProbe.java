package com.citylens;

import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 每个故障只用一个本地计时器，按制造故障、观察异常、验证恢复的顺序记录。 用 UTC 标记开始时刻便于对照服务日志，用单调时钟计算耗时，避免系统校时导致负数。
 * 打印的只有固定场景、时间和计数，不把账号、令牌、订单号写进报告或指标标签。
 */
public final class FaultProbe {
  private final String scenario;
  private final Instant startedAt = Instant.now();
  private final long start = System.nanoTime();
  private long discovery;
  private boolean recovered;

  private FaultProbe(String scenario) {
    this.scenario = scenario;
  }

  public static FaultProbe start(String scenario) {
    return new FaultProbe(scenario);
  }

  /** 只在业务断言已经证明异常存在后调用。此值是测试发现异常的时间，不等同于线上告警延迟。 */
  public void detected() {
    if (discovery != 0) {
      throw new IllegalStateException("本次故障已经登记");
    }
    discovery = System.nanoTime();
    System.out.printf(
        Locale.ROOT,
        "FAULT %s start=%s detectedUs=%d%n",
        scenario,
        startedAt,
        TimeUnit.NANOSECONDS.toMicros(discovery - start));
  }

  /** 完成库存、消息或业务数据复核后再计时。重复事件被直接忽略时没有补写，传入零。 */
  public void restored(int repaired) {
    if (discovery == 0 || recovered || repaired < 0) {
      throw new IllegalStateException("请先记录异常，并且只确认一次恢复");
    }
    recovered = true;
    System.out.printf(
        Locale.ROOT,
        "RECOVERY %s recoveryUs=%d repaired=%d%n",
        scenario,
        TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - discovery),
        repaired);
  }
}
