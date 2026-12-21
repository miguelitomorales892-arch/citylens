package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.mapper.InterestMapper;
import com.citylens.service.IInterestService;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 分数只描述当前项目里的品类偏好，便于从明细追溯。没有可靠标签的笔记不从文本猜测兴趣。 */
@Service
@RequiredArgsConstructor
public class InterestServiceImpl implements IInterestService {
  private final InterestMapper signals;
  // 版本一权重是初始配置。只有固定规则和计算时点才能比较两次结果，不能据此声称线上效果提升。
  private static final Map<String, Integer> WEIGHTS =
      Map.of("VISIT", 1, "LIKE", 2, "COMMENT", 3, "CLAIM", 2, "ORDER", 3, "PAID", 5, "USE", 6);
  private static final long HALF_LIFE = TimeUnit.DAYS.toMillis(14);

  private static final class Category {
    final long type;
    double score;
    int count;
    long latest;
    final Map<String, Integer> reasons = new LinkedHashMap<>();

    Category(long type) {
      this.type = type;
    }

    void add(String action, long when, long asOf) {
      // 把毫秒差转为浮点数后再除，保留不足一天的衰减，避免每天零点出现分数突变。
      score += WEIGHTS.get(action) * Math.pow(0.5, (asOf - when) / (double) HALF_LIFE);
      count++;
      latest = Math.max(latest, when);
      reasons.merge(action, 1, Integer::sum);
    }

    Map<String, Object> view() {
      return Map.of(
          "type_id", type, "score", score, "count", count, "latest_ms", latest, "actions", reasons);
    }
  }

  @Override
  @Transactional
  public Result<Map<String, Object>> profile(long user, long asOf, boolean rebuild) {
    if (user <= 0 || asOf <= 0 || asOf == Long.MAX_VALUE) {
      return Result.fail("用户或计算时间无效");
    }
    long start = Math.max(0, asOf - TimeUnit.DAYS.toMillis(90));
    // 增量表保留每条事件的时刻，查询时再算衰减。重建时独立从事实表读分，并按事件主键补齐缺口。
    if (rebuild) {
      signals.rebuild(user);
    }
    Map<Long, Category> categories = new HashMap<>();
    for (var row : signals.signals(user, start, asOf + 1, rebuild)) {
      String action = String.valueOf(row.get("action"));
      if (!WEIGHTS.containsKey(action)) {
        continue;
      }
      long type = ((Number) row.get("type_id")).longValue();
      long when = ((Number) row.get("occurred_at_ms")).longValue();
      categories.computeIfAbsent(type, Category::new).add(action, when, asOf);
    }
    var ranked =
        categories.values().stream()
            .sorted(
                Comparator.comparingDouble((Category c) -> c.score)
                    .reversed()
                    .thenComparingLong(c -> c.type))
            .map(Category::view)
            .toList();
    // 冷启动保持空集合，让推荐服务走附近或热门候选，不混入其他人的偏好。
    return Result.ok(Map.of("version", 1, "as_of_ms", asOf, "interests", ranked));
  }
}
