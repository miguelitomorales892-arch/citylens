package com.citylens.agent.orchestration;

import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.ShopPlan.Filters;
import com.citylens.agent.notes.NoteQuestion;
import com.citylens.agent.tools.BusinessHours;
import com.citylens.agent.tools.ShopDiscovery.Item;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Java 根据本地业务日期推算到店时段。场景给出可撤销的默认分类，不推断门店设施。 */
record VisitPlan(Filters filters, boolean enabled, LocalDateTime at) {
  private static final String DEFAULT_CATEGORY = "sceneCategory";
  private static final String DATE = "visitDate";
  private static final String QUIET = "quietPeriod";

  static VisitPlan resolve(ShopPlan plan, Filters prior, boolean enabled, LocalDate today) {
    return resolve(plan, prior, enabled, today, "");
  }

  static VisitPlan resolve(
      ShopPlan plan, Filters prior, boolean enabled, LocalDate today, String message) {
    var explicit = new HashMap<>(prior.values());
    if (prior.on(DEFAULT_CATEGORY)) {
      explicit.remove(DEFAULT_CATEGORY);
      explicit.remove("category");
    }
    if (plan.removals().contains("category")) {
      // 用户明确说过“不限分类”，后续改预算或翻页也不能再套场景默认值。
      explicit.put(DEFAULT_CATEGORY, false);
    } else if (plan.changes().containsKey("category")) {
      explicit.remove(DEFAULT_CATEGORY);
    }
    if (plan.removals().contains("preferences.quiet")) {
      explicit.remove(QUIET);
    } else if (plan.changes().containsKey("preferences.quiet")) {
      String quiet = NoteQuestion.time(message.replaceAll("(?:下午|晚上)(?=[0-9零一二两三四五六七八九十])", ""));
      if (!quiet.equals("不限时段")) {
        explicit.put(QUIET, quiet);
      }
    }
    if (enabled
        && prior.text("visitTime") != null
        && !plan.changes().containsKey("visitTime")
        && (plan.changes().containsKey("visitDay") || plan.changes().containsKey("scene"))
        && (message.contains("今晚")
            || message.contains("明晚")
            || message.contains("晚上")
            || message.contains("晚间"))
        && LocalTime.parse(prior.text("visitTime")).getHour() < 17) {
      explicit.remove("visitTime");
    }
    Filters merged = plan.apply(new Filters(explicit, prior.size()));
    var values = new HashMap<>(merged.values());
    if (enabled
        && merged.text("scene") != null
        && merged.text("category") == null
        && !merged.values().containsKey(DEFAULT_CATEGORY)) {
      String category =
          switch (merged.text("scene")) {
            case "dinner", "group" -> "美食";
            case "chat", "work" -> "咖啡";
            default -> throw new IllegalArgumentException();
          };
      values.put("category", category);
      values.put(DEFAULT_CATEGORY, true);
    }
    LocalDateTime visit = null;
    if (merged.text("visitTime") == null) {
      values.remove(DATE);
    } else {
      // 翻页、补查或只改预算时，即使跨午夜也继续沿用已确定的到店日期。
      if (!values.containsKey(DATE)
          || plan.changes().containsKey("visitDay")
          || plan.removals().contains("visitDay")) {
        values.put(
            DATE,
            ("tomorrow".equals(merged.text("visitDay")) ? today.plusDays(1) : today).toString());
      }
      if (enabled) {
        visit =
            LocalDateTime.of(
                LocalDate.parse((String) values.get(DATE)),
                LocalTime.parse(merged.text("visitTime")));
      }
    }
    return new VisitPlan(new Filters(Map.copyOf(values), merged.size()), enabled, visit);
  }

  static Map<String, Object> publicFilters(Filters f) {
    if (!f.values().containsKey(DEFAULT_CATEGORY)
        && f.text(DATE) == null
        && f.text(QUIET) == null) {
      return f.values();
    }
    var values = new HashMap<>(f.values());
    values.remove(DEFAULT_CATEGORY);
    values.remove(DATE);
    values.remove(QUIET);
    return Map.copyOf(values);
  }

  boolean requested() {
    return filters.text("scene") != null
        || filters.text("facility") != null
        || filters.text("visitDay") != null
        || filters.text("visitTime") != null;
  }

  boolean wifi() {
    return "wifi".equals(filters.text("facility")) || "both".equals(filters.text("facility"));
  }

  boolean socket() {
    return "socket".equals(filters.text("facility")) || "both".equals(filters.text("facility"));
  }

  String period(String fallback) {
    if (at == null) {
      return Objects.requireNonNullElse(filters.text(QUIET), fallback);
    }
    int hour = at.getHour();
    String slot =
        hour >= 17 && hour < 22
            ? "晚餐"
            : hour >= 14 && hour < 17 ? "下午" : hour >= 11 && hour < 14 ? "午餐" : null;
    if (slot == null || "special".equals(filters.text("visitDay"))) {
      return "时段待核验";
    }
    return (at.getDayOfWeek().getValue() <= 5 ? "工作日" : "周末") + slot;
  }

  boolean conflictsWithQuietPeriod() {
    String requested = filters.text(QUIET);
    if (requested == null || at == null) {
      return false;
    }
    String actual = period("不限时段");
    return !actual.equals("时段待核验") && !actual.contains(requested);
  }

  record Screen(List<Item> shops, int unknown, int closed) {}

  Screen screen(List<Item> items) {
    if (at == null) {
      return new Screen(items, 0, 0);
    }
    var open = new ArrayList<Item>();
    int unknown = 0;
    int closed = 0;
    for (Item item : items) {
      switch (BusinessHours.evaluate(
          item.openHours(), at, "special".equals(filters.text("visitDay")))) {
        case OPEN -> open.add(item);
        case CLOSED -> closed++;
        case UNKNOWN -> unknown++;
      }
    }
    return new Screen(List.copyOf(open), unknown, closed);
  }

  String hours(Item item) {
    return at == null
        ? null
        : "按登记时段推算，"
            + at.toLocalDate()
            + " "
            + at.toLocalTime()
            + " 在营业时段内（"
            + item.openHours().strip()
            + "）";
  }

  boolean incomplete(Screen screen) {
    return !enabled && requested() || wifi() || screen.unknown() > 0;
  }

  String explain(Screen screen) {
    if (!requested()) {
      return "";
    }
    if (!enabled) {
      return "场景功能已关闭，本轮仅按明确的基础条件查找，场景、时段或设施未核验。";
    }
    String text =
        filters.on(DEFAULT_CATEGORY) ? "先按" + filters.text("category") + "查找，可指定其他分类。" : "";
    String advice =
        switch (Objects.toString(filters.text("scene"), "")) {
          case "group" -> "聚餐人数、桌位和包厢需另行确认。";
          case "work" -> "看书或办公条件以明确证据为准。";
          case "chat" -> "聊天环境以相应时段的笔记为准。";
          default -> "";
        };
    text += advice;
    if (at != null) {
      text += "本页按登记时段推算，不能保证临时营业、接单或空位。";
      if (screen.closed() > 0) {
        text += screen.closed() + "家不在登记时段内。";
      }
      if (screen.unknown() > 0) {
        text += screen.unknown() + "家时段不明，未列为符合。";
      }
    }
    if (wifi()) {
      text += "暂时无法核实 Wi-Fi。";
    }
    return text;
  }
}
