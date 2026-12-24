package com.citylens.agent.orchestration;

import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.ShopPlan.Filters;
import com.citylens.agent.dto.TurnReply.Alternative;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** 只允许服务端从当前条件计算单项变更。会话只记曾展示的字段，不存试查结果、位置或门店。 */
final class SearchAlternatives {
  static final String RADIUS = "radiusMeters";
  static final String PRICE = "maxPrice";
  private static final long PROBE_BUDGET = TimeUnit.MILLISECONDS.toNanos(1100);

  private SearchAlternatives() {}

  private static Alternative option(Filters filters, String field) {
    Integer old = filters.number(field);
    if (old == null) {
      return null;
    }
    if (RADIUS.equals(field) && old < 5000 && !filters.on("lockRadius")) {
      int value = Math.min(5000, old * 2);
      return new Alternative(field, value, "距离从" + old + "米放宽到" + value + "米");
    }
    if (PRICE.equals(field) && old < 99999 && !filters.on("lockPrice")) {
      int value = Math.min(99999, old + Math.max(10, (old + 4) / 5));
      return new Alternative(field, value, "人均上限从" + old + "元提高到" + value + "元");
    }
    return null;
  }

  static List<Alternative> describe(Filters filters, List<String> fields) {
    if (fields == null || fields.isEmpty()) {
      return null;
    }
    return fields.stream().map(field -> option(filters, field)).toList();
  }

  static ShopPlan choose(Filters prior, String field, List<String> offered) {
    if (offered == null || !offered.contains(field)) {
      return null;
    }
    return delta(prior, field);
  }

  private static ShopPlan delta(Filters prior, String field) {
    Alternative option = option(prior, field);
    return option == null
        ? null
        : new ShopPlan("discover", Map.of(field, option.value()), Set.of(), null);
  }

  // 只在完整基础查询确实为空时执行。原 SQL 的超时为 1 秒，每次发起前重新检查余量。
  static List<String> probe(Filters original, long deadline, Predicate<Filters> exists) {
    var found = new ArrayList<String>(2);
    for (String field : List.of(RADIUS, PRICE)) {
      if (deadline - System.nanoTime() < PROBE_BUDGET || Thread.currentThread().isInterrupted()) {
        break;
      }
      ShopPlan change = delta(original, field);
      if (change == null) {
        continue;
      }
      try {
        if (exists.test(change.apply(original))) {
          found.add(field);
        }
      } catch (RuntimeException unavailable) {
        // 可选试查失败不能覆盖正式查询的结论，也不能重试或把失败解释为无匹配。
        return List.of();
      }
    }
    return List.copyOf(found);
  }

  static String explanation(Filters f, List<String> options) {
    if (!options.isEmpty()) {
      String text = "试查发现符合基础筛选的门店。选一项后，会按全部要求重新查询。";
      if (f.values().containsKey("preferences")) {
        text += "包厢或环境仍需核对笔记。";
      }
      if (f.text("voucherNeed") != null) {
        text += "优惠券仍需核实。";
      }
      if (f.text("visitTime") != null) {
        text += "登记营业时段仍需核对。";
      }
      return text;
    }
    if (f.on("lockPrice")
        && f.on("lockRadius")
        && f.number(PRICE) != null
        && f.number(RADIUS) != null) {
      return "距离和人均上限都已锁定。想调整哪一项？";
    }
    return f.number(RADIUS) != null && f.number(RADIUS) == 5000 ? "已达5公里上限，可改用商圈查找。" : "";
  }
}
