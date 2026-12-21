package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.service.IBehaviorAggregationService;
import com.citylens.service.IShopHeatService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Service
public class ShopHeatServiceImpl implements IShopHeatService {
  private final IBehaviorAggregationService aggregation;
  private final StringRedisTemplate redis;
  // Boot 4 默认使用 tools.jackson 下的 Jackson 3 映射器。刷新和读取都复用容器的 JSON 配置，
  // Redis 中仍保存热榜行组成的 JSON 数组，旧快照可以按原键名一直使用到过期。
  private final ObjectMapper json;

  @Value("${citylens.analytics.enabled:false}")
  private boolean enabled;

  public ShopHeatServiceImpl(
      IBehaviorAggregationService aggregation, StringRedisTemplate redis, ObjectMapper json) {
    this.aggregation = aggregation;
    this.redis = redis;
    this.json = json;
  }

  @Scheduled(fixedDelay = 5000)
  @Override
  public void refresh() {
    if (!enabled) {
      return;
    }
    for (int window : new int[] {5, 60}) {
      try {
        redis
            .opsForValue()
            .set(
                "analytics:heat:" + window,
                json.writeValueAsString(aggregation.ranking(window, 100)),
                15,
                TimeUnit.SECONDS);
      } catch (Exception failure) {
        /* Durable buckets remain available for rebuilding the disposable snapshot. */
      }
    }
  }

  @Override
  public Result ranking(int windowMinutes, int limit) {
    if (!enabled) {
      return Result.fail("商家热度统计未启用");
    }
    if ((windowMinutes != 5 && windowMinutes != 60) || limit < 1 || limit > 100) {
      return Result.fail("窗口仅支持 5 或 60 分钟，条数 1～100");
    }
    List<Map<String, Object>> rows = null;
    try {
      String snapshot = redis.opsForValue().get("analytics:heat:" + windowMinutes);
      if (snapshot != null) {
        // TypeReference 也要换到 tools.jackson.core.type，才能匹配 Jackson 3 的 readValue。
        // 保留 List 和每行 Map 的嵌套泛型，让反序列化后的行仍可按原字段名读取热度和店铺 ID。
        rows = json.readValue(snapshot, new TypeReference<List<Map<String, Object>>>() {});
      }
    } catch (Exception unavailable) {
      /* Rebuild from durable facts if Redis is unavailable. */
    }
    if (rows == null) {
      rows = aggregation.ranking(windowMinutes, limit);
    }
    return Result.ok(rows.subList(0, Math.min(limit, rows.size())));
  }
}
