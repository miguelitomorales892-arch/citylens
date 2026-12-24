package com.citylens.agent.dto;

import com.citylens.agent.security.DiscoveryQuestion;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 仅传递当轮公开增量。用户身份、授权、分页和候选引用完全由 Java 校验。 */
public record ShopPlan(
    String outcome, Map<String, Object> changes, Set<String> removals, Integer limit) {
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private static final Set<String> CLEARABLE =
      Set.of(
          "category",
          "keyword",
          "area",
          "maxPrice",
          "radiusMeters",
          "minScore",
          "voucherNeed",
          "sort",
          "preferences.quiet",
          "preferences.privateRoom",
          "lockPrice",
          "lockRadius",
          "scene",
          "visitDay",
          "visitTime",
          "facility",
          "facility.socket",
          "facility.wifi");

  public record Filters(Map<String, Object> values, int size) {
    public static Filters empty() {
      return new Filters(Map.of(), 3);
    }

    public String text(String k) {
      return (String) values.get(k);
    }

    public boolean on(String k) {
      return Boolean.TRUE.equals(values.get(k));
    }

    public Integer number(String k) {
      return (Integer) values.get(k);
    }

    public boolean nearby() {
      return values.containsKey("radiusMeters") || "distance".equals(text("sort"));
    }

    public boolean pending() {
      return values.containsKey("preferences") || values.containsKey("voucherNeed");
    }
  }

  public static ShopPlan result(String outcome) {
    return new ShopPlan(outcome, Map.of(), Set.of(), null);
  }

  private static void require(boolean ok) {
    if (!ok) {
      throw new IllegalArgumentException();
    }
  }

  private static String choice(JsonNode node, Set<String> choices) {
    require(node.isString() && choices.contains(node.stringValue()));
    return node.stringValue();
  }

  private static int number(JsonNode node, int min, int max) {
    require(
        node.isIntegralNumber()
            && node.canConvertToInt()
            && node.intValue() >= min
            && node.intValue() <= max);
    return node.intValue();
  }

  public static ShopPlan decode(byte[] bytes, String id) {
    require(bytes.length <= 32768);
    try {
      JsonNode root = JSON.readTree(bytes);
      require(root.isObject() && id.equals(root.path("requestId").stringValue()));
      if ("clarify".equals(root.path("intent").stringValue())) {
        require(root.size() == 3);
        return result(
            choice(
                root.path("reason"),
                Set.of("unsupported", "radius_limit", "budget_scope", "time_scope")));
      }
      require("find_shops".equals(root.path("intent").stringValue()));
      Integer limit = root.has("limit") ? number(root.path("limit"), 1, 20) : null;
      require(root.size() == (limit == null ? 4 : 5));
      JsonNode set = root.path("set");
      JsonNode clear = root.path("clear");
      require(
          set.isObject()
              && clear.isArray()
              && (!set.isEmpty() || !clear.isEmpty() || limit != null));
      Map<String, Object> delta = new HashMap<>();
      for (var field : set.properties()) {
        String key = field.getKey();
        JsonNode node = field.getValue();
        if (key.equals("preferences")) {
          require(node.isArray() && !node.isEmpty() && node.size() <= 2);
          for (JsonNode pref : node) {
            require(pref.isObject() && pref.size() == 2);
            String feature = choice(pref.path("feature"), Set.of("quiet", "privateRoom"));
            String strength =
                choice(pref.path("strength"), Set.of("prefer", "priority", "required"));
            require(delta.put("preferences." + feature, strength) == null);
          }
        } else {
          Object value =
              switch (key) {
                case "category" -> choice(node, DiscoveryQuestion.CATEGORIES);
                case "keyword" -> choice(node, DiscoveryQuestion.KEYWORDS);
                case "area" -> choice(node, DiscoveryQuestion.AREAS);
                case "maxPrice" -> number(node, 0, 99999);
                case "radiusMeters" -> number(node, 1, 5000);
                case "minScore" -> number(node, 0, 50);
                case "sort" -> choice(node, Set.of("default", "distance", "price", "score"));
                case "voucherNeed" -> choice(node, Set.of("listed", "orderable", "applicable"));
                case "scene" -> choice(node, Set.of("dinner", "chat", "work", "group"));
                case "visitDay" -> choice(node, Set.of("today", "tomorrow", "special"));
                case "visitTime" -> {
                  require(
                      node.isString()
                          && node.stringValue().matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]"));
                  yield node.stringValue();
                }
                case "facility" -> choice(node, Set.of("socket", "wifi", "both"));
                case "recommend", "personalize", "lockPrice", "lockRadius", "facilityRequired" -> {
                  require(node.isBoolean());
                  yield node.booleanValue();
                }
                default -> throw new IllegalArgumentException();
              };
          delta.put(key, value);
        }
      }
      Set<String> removed = new HashSet<>();
      for (JsonNode field : clear) {
        String key = choice(field, CLEARABLE);
        require(!delta.containsKey(key) && removed.add(key));
        require(!key.startsWith("facility.") || !delta.containsKey("facility"));
      }
      require(!delta.containsKey("facilityRequired") || delta.containsKey("facility"));
      require(!removed.contains("maxPrice") || !Boolean.TRUE.equals(delta.get("lockPrice")));
      require(!removed.contains("radiusMeters") || !Boolean.TRUE.equals(delta.get("lockRadius")));
      return new ShopPlan("discover", Map.copyOf(delta), Set.copyOf(removed), limit);
    } catch (JacksonException invalid) {
      throw new IllegalArgumentException();
    }
  }

  /** 兼容旧规划器时，不能把“取消插座”一类的单项请求当成取消全部设施。 */
  public boolean allowsFacilityChange(Filters old, String question) {
    if (!old.on("facilityRequired")) {
      return true;
    }
    if (changes.containsKey("facility")
        && (!changes.get("facility").equals(old.text("facility"))
            || Boolean.FALSE.equals(changes.get("facilityRequired")))) {
      return false;
    }
    return removals.stream()
        .filter(key -> key.startsWith("facility"))
        .allMatch(key -> DiscoveryQuestion.allowsFacilityClear(question, key));
  }

  public Filters apply(Filters old) {
    Map<String, Object> merged = new HashMap<>(old.values());
    if (removals.contains("maxPrice")) {
      merged.remove("lockPrice");
    }
    if (removals.contains("radiusMeters")) {
      merged.remove("lockRadius");
    }
    Map<String, String> preferences = new HashMap<>();
    if (merged.remove("preferences") instanceof Map<?, ?> previous) {
      previous.forEach((k, v) -> preferences.put((String) k, (String) v));
    }
    for (String k : removals) {
      if (k.startsWith("preferences.")) {
        preferences.remove(k.substring("preferences.".length()));
      } else if (k.equals("facility") || k.equals("facility." + merged.get("facility"))) {
        merged.remove("facility");
        merged.remove("facilityRequired");
      } else if (k.startsWith("facility.") && "both".equals(merged.get("facility"))) {
        // 只取消其中一项时，另一项继续沿用原来的强度。
        merged.put("facility", k.equals("facility.socket") ? "wifi" : "socket");
      } else {
        merged.remove(k);
      }
    }
    for (var change : changes.entrySet()) {
      String k = change.getKey();
      if (k.startsWith("preferences.")) {
        preferences.put(k.substring("preferences.".length()), (String) change.getValue());
      } else {
        merged.put(k, change.getValue());
      }
    }
    if (!preferences.isEmpty()) {
      merged.put("preferences", Map.copyOf(preferences));
    }
    return new Filters(Map.copyOf(merged), limit == null ? old.size() : limit);
  }
}
