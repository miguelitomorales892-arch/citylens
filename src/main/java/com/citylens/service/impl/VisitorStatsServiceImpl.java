package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.mapper.VisitorStatsMapper;
import com.citylens.service.IVisitorStatsService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/** 日 UV 采用事件发生日，晚到和重放都归原日期。匿名浏览器与登录用户可能是同一个人，不能相加。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VisitorStatsServiceImpl implements IVisitorStatsService {
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private final VisitorStatsMapper stats;
  private final StringRedisTemplate redis;

  private static String key(long shopId, LocalDate date) {
    return "uv:anonymous:" + shopId + ":" + date;
  }

  private static Instant start(LocalDate date) {
    return date.atStartOfDay(ZONE).toInstant();
  }

  @Override
  public void record(long shopId, String visitorId, long occurredAt) {
    LocalDate day = Instant.ofEpochMilli(occurredAt).atZone(ZONE).toLocalDate();
    Instant until = start(day.plusDays(35));
    if (!until.isAfter(Instant.now())) {
      return;
    }
    String key = key(shopId, day);
    try {
      // PFADD 重复写入同一个标识不会增加基数。固定过期点避免重放一条旧事件延长整天的保留期。
      redis.opsForHyperLogLog().add(key, visitorId);
      redis.expireAt(key, until);
    } catch (RuntimeException unavailable) {
      // Redis 是估算副本。统计库已提交后不能因副本故障阻塞同分区后续业务事件。
      log.warn("店铺 {} 在 {} 的访客估算暂未更新，精确值仍可查询", shopId, day);
    }
  }

  @Override
  public Result<Map<String, Object>> summary(long shopId, LocalDate end, int days) {
    if (shopId <= 0
        || end == null
        || (days != 1 && days != 7)
        || end.isAfter(LocalDate.now(ZONE))
        || end.getYear() < 1970) {
      return Result.fail("请指定有效店铺和已开始的日或周窗口");
    }
    LocalDate first = end.minusDays(days - 1L);
    var data =
        new LinkedHashMap<>(
            stats.summary(
                shopId, start(first).toEpochMilli(), start(end.plusDays(1)).toEpochMilli()));
    long exact = ((Number) data.get("anonymous_uv")).longValue();
    // 多键 PFCOUNT 取并集而非求和。只对全部日期都在保留期内的窗口给出估计值。
    if (start(first.plusDays(35)).isAfter(Instant.now())) {
      try {
        String[] keys =
            first.datesUntil(end.plusDays(1)).map(day -> key(shopId, day)).toArray(String[]::new);
        Long estimate = redis.opsForHyperLogLog().size(keys);
        if (estimate != null && (estimate != 0 || exact == 0)) {
          data.put("anonymous_estimate", estimate);
          data.put("absolute_error", Math.abs(estimate - exact));
          if (exact != 0) {
            data.put("relative_error", Math.abs(estimate - exact) / (double) exact);
          }
        }
      } catch (RuntimeException unavailable) {
        log.warn("店铺 {} 的 UV 估算暂不可用，返回精确值", shopId);
      }
    }
    data.put("estimate_available", data.containsKey("anonymous_estimate"));
    return Result.ok(data);
  }
}
