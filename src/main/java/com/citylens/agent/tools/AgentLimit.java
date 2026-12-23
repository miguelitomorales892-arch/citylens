package com.citylens.agent.tools;

import com.citylens.agent.dto.TurnFailure;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;

/** 仅在实际拒绝请求的位置计数，回放已存的 429 不重复计数。标签来自固定枚举。 */
public enum AgentLimit {
  SHARED_ORDER,
  AGENT_READS,
  AGENT_OPERATIONS,
  WINDOW_BOUNDARY,
  ORDER_CONCURRENCY,
  SHOP_CONCURRENCY,
  TOOL_USER,
  PUBLIC_GLOBAL,
  TOOL_GLOBAL,
  TURN_USER,
  TURN_GLOBAL,
  REQUEST_CONCURRENCY;

  public void record(MeterRegistry meters) {
    meters.counter("citylens.agent.limited", "reason", name().toLowerCase(Locale.ROOT)).increment();
  }

  public TurnFailure reject(MeterRegistry meters) {
    record(meters);
    return new TurnFailure(429);
  }
}
