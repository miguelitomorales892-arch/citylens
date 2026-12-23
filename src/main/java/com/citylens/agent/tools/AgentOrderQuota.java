package com.citylens.agent.tools;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.reliability.RedisScripts;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/** 按原站真实查单窗口一次性预留本次读取额度，不重试结果未知的扣减。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class AgentOrderQuota {
  private static final RedisScript<Long> RESERVE = RedisScripts.number("agent/order-quota.lua");
  private final StringRedisTemplate redis;
  private final MeterRegistry meters;

  public AgentOrderQuota(StringRedisTemplate redis, MeterRegistry meters) {
    this.redis = redis;
    this.meters = meters;
  }

  public void reserve(String user, int reads, boolean operation) {
    if (reads != 1 && !(operation && reads == 2)) {
      throw new IllegalArgumentException("invalid order read cost");
    }
    var keys =
        List.of(
            "limit:order-read:" + user,
            "limit:agent:order-read:" + user,
            "limit:agent:order:" + user);
    String cost = Integer.toString(reads);
    String action = operation ? "1" : "0";
    Long result = redis.execute(RESERVE, keys, cost, action);
    // Lua 仅在原窗口剩余不足 1 毫秒、且尚未写入任何键时返回 0。
    // 跨过这个边界后再按最新窗口原子核验一次。超限、异常和丢回包均不重试。
    if (Long.valueOf(0).equals(result)) {
      try {
        Thread.sleep(2);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new TurnFailure(503);
      }
      result = redis.execute(RESERVE, keys, cost, action);
    }
    if (result == null || result < 0 || result > 4) {
      throw new TurnFailure(503);
    }
    switch (result.intValue()) {
      case 0 -> throw AgentLimit.WINDOW_BOUNDARY.reject(meters);
      case 1 -> {
        return;
      }
      case 2 -> throw AgentLimit.SHARED_ORDER.reject(meters);
      case 3 -> throw AgentLimit.AGENT_READS.reject(meters);
      case 4 -> throw AgentLimit.AGENT_OPERATIONS.reject(meters);
      default -> throw new TurnFailure(503);
    }
  }
}
