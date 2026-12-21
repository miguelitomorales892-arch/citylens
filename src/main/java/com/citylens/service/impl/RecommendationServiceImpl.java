package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.mapper.RecommendationMapper;
import com.citylens.service.IInterestService;
import com.citylens.service.IRecommendationService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 先召回、再打分、最后调整重复品类。每一项都可以用单店数据手算，便于跟踪推荐理由。 */
@Service
@RequiredArgsConstructor
public class RecommendationServiceImpl implements IRecommendationService {
  private final IInterestService interests;
  private final RecommendationMapper shops;

  private static long number(Map<String, Object> row, String key) {
    return row.get(key) instanceof Number n ? n.longValue() : 0;
  }

  @Override
  public Result<List<Map<String, Object>>> recommend(
      Long user, Double x, Double y, int limit, long asOf) {
    if (limit < 1
        || limit > 20
        || asOf <= 0
        || asOf == Long.MAX_VALUE
        || (x == null) != (y == null)
        || x != null
            && (!Double.isFinite(x)
                || !Double.isFinite(y)
                || Math.abs(x) > 180
                || Math.abs(y) > 90)) {
      return Result.fail("请检查经纬度或推荐条数");
    }
    Map<Long, Double> preference = preferences(user, asOf);
    long start = asOf - TimeUnit.DAYS.toMillis(7);
    var candidates = shops.candidates(new ArrayList<>(preference.keySet()), x, y, start, asOf + 1);
    // 热度相对本批最高分归一化。没有访问时保留零分，由历史销量和编号确定稳定的冷启动顺序。
    double peak =
        Math.max(1, candidates.stream().mapToLong(row -> number(row, "heat")).max().orElse(0));
    List<Map<String, Object>> ranked = new ArrayList<>();
    for (var row : candidates) {
      double interest = 0.5 * preference.getOrDefault(number(row, "type_id"), 0.0);
      double nearby =
          row.get("distance_m") instanceof Number distance
              ? 0.3 / (1 + distance.doubleValue() / 1000)
              : 0;
      double popular = 0.2 * number(row, "heat") / peak;
      var item = new LinkedHashMap<>(row);
      item.put("rank_score", interest + nearby + popular);
      // 展示得分贡献最大的依据，缺画像时不能把热门结果说成用户偏好。
      item.put(
          "reason",
          interest > 0 && interest >= Math.max(nearby, popular)
              ? "常看品类"
              : nearby > 0 && nearby >= popular ? "距离较近" : popular > 0 ? "近七天热门" : "人气店铺");
      ranked.add(item);
    }
    ranked.sort(
        Comparator.<Map<String, Object>>comparingDouble(
                row -> ((Number) row.get("rank_score")).doubleValue())
            .reversed()
            .thenComparing(
                Comparator.<Map<String, Object>>comparingLong(row -> number(row, "sold"))
                    .reversed())
            .thenComparingLong(row -> number(row, "id")));
    // 同一品类第三家开始进入候补区。若本地只有一种品类，第二轮仍能补足结果。
    Map<Long, Integer> perType = new HashMap<>();
    List<Map<String, Object>> first = new ArrayList<>();
    List<Map<String, Object>> rest = new ArrayList<>();
    for (var row : ranked) {
      int index = perType.merge(number(row, "type_id"), 1, Integer::sum);
      (index <= 2 ? first : rest).add(row);
    }
    first.addAll(rest);
    return Result.ok(first.stream().limit(limit).toList());
  }

  private Map<Long, Double> preferences(Long user, long asOf) {
    Map<Long, Double> result = new LinkedHashMap<>();
    if (user == null) {
      return result;
    }
    // 画像接口已按分数倒序，只取前五类，避免极低频的旧行为扩张候选集。
    var data = interests.profile(user, asOf, false).getData();
    if (data == null || !(data.get("interests") instanceof List<?> rows)) {
      return result;
    }
    double top = 0;
    for (Object item : rows) {
      if (item instanceof Map<?, ?> row) {
        double score = ((Number) row.get("score")).doubleValue();
        top = Math.max(top, score);
        if (top > 0) {
          result.put(((Number) row.get("type_id")).longValue(), score / top);
        }
        if (result.size() == 5) {
          break;
        }
      }
    }
    return result;
  }
}
