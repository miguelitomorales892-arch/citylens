package com.citylens.agent.tools;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnRequest.Location;
import com.citylens.agent.tools.DiscoveryMapper.Bounds;
import com.citylens.dto.Result;
import com.citylens.dto.ShopSearchDTO;
import com.citylens.entity.Shop;
import com.citylens.entity.ShopType;
import com.citylens.service.IInterestService;
import com.citylens.service.IRecommendationService;
import com.citylens.service.IShopService;
import com.citylens.service.IShopTypeService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 只在已鉴权的助手线程内调用。位置仅限本轮，个性化须经用户主动选择并已授权。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
@MapperScan(basePackageClasses = DiscoveryMapper.class, annotationClass = Mapper.class)
@RequiredArgsConstructor
public class ShopDiscovery {
  private final IShopTypeService types;
  private final IShopService shops;
  private final IRecommendationService recommendations;
  private final IInterestService interests;
  private final DiscoveryMapper mapper;

  public record Query(
      Long typeId,
      String keyword,
      String area,
      Long maxPrice,
      Integer minScore,
      Integer radiusMeters,
      String sort,
      Double x,
      Double y,
      boolean recommend,
      boolean profile,
      int page,
      int size) {

    @Override
    public String toString() {
      return "DiscoveryQuery[redacted]";
    }

    private boolean automatic() {
      return sort == null || sort.equals("default");
    }

    private String order() {
      return automatic() ? (x == null ? "score" : "distance") : sort;
    }

    private boolean mayPersonalize() {
      // 同一品类的信号相同，明确指定排序时也不需要画像。
      return recommend && profile && automatic() && typeId == null;
    }

    private boolean unconstrained() {
      return recommend
          && typeId == null
          && keyword == null
          && area == null
          && maxPrice == null
          && minScore == null
          && x == null
          && automatic();
    }

    private static boolean invalidText(String text) {
      return text != null
          && (text.isBlank()
              || text.codePointCount(0, text.length()) > 64
              || text.codePoints().anyMatch(Character::isISOControl)
              || text.contains("%")
              || text.contains("_")
              || text.contains("\\"));
    }

    private void validate() {
      if (page < 1
          || page > 100000
          || size < 1
          || size > 20
          || (typeId == null ? !recommend : typeId <= 0)
          || invalidText(keyword)
          || invalidText(area)
          || (maxPrice != null && (maxPrice < 0 || maxPrice > Integer.MAX_VALUE))
          || (minScore != null && (minScore < 0 || minScore > 50))
          || (radiusMeters != null && (radiusMeters < 1 || radiusMeters > 5000 || x == null))
          || ((x == null) != (y == null))
          || (x != null
              && (!Double.isFinite(x)
                  || Math.abs(x) > 180
                  || !Double.isFinite(y)
                  || Math.abs(y) > 90))
          || !Set.of("score", "price", "distance").contains(order())
          || (order().equals("distance") && x == null)) {
        throw new TurnFailure(400);
      }
    }
  }

  public record Item(
      String id,
      String name,
      String typeId,
      String area,
      String address,
      Long avgPrice,
      Integer score,
      Double x,
      Double y,
      Double distance,
      String reason,
      String openHours) {
    /** 仅给本轮已授权的对比补充距离，绝不把新坐标带入原来的排序与半径。 */
    public Item located(Location origin) {
      Double meters =
          origin == null || x == null || y == null
              ? null
              : metersBetween(origin.x(), origin.y(), x, y);
      return new Item(
          id, name, typeId, area, address, avgPrice, score, x, y, meters, reason, openHours);
    }

    public Item(
        String id,
        String name,
        String typeId,
        String area,
        String address,
        Long avgPrice,
        Integer score,
        Double x,
        Double y,
        Double distance,
        String reason) {
      this(id, name, typeId, area, address, avgPrice, score, x, y, distance, reason, null);
    }
  }

  public record Page(List<Item> items, boolean hasMore, boolean personalized, boolean changed) {
    public Page {
      items = List.copyOf(items);
    }
  }

  private record Selection(List<Shop> shops, Map<Long, String> reasons, boolean more) {}

  /** 分类名称必须唯一匹配站点目录。缺失或重名时交由上层追问。 */
  public Long typeId(String name) {
    if (name == null || name.isBlank() || name.length() > 64) {
      return null;
    }
    Long found = null;
    for (Object obj : rows(types.queryTypeList())) {
      if (obj instanceof ShopType t && name.strip().equals(t.getName())) {
        if (found != null || t.getId() == null || t.getId() <= 0) {
          return null;
        }
        found = t.getId();
      }
    }
    return found;
  }

  public Page find(long userId, Query q) {
    if (q == null || userId <= 0) {
      throw new TurnFailure(400);
    }
    q.validate();
    Selection selection;
    if (q.unconstrained()) {
      selection = ranking(q, userId);
    } else if (!q.recommend() && (q.radiusMeters() == null || q.radiusMeters() == 5000)) {
      selection = original(q);
    } else {
      selection = filtered(q, userId);
    }
    return hydrate(q, selection);
  }

  /** 仅核对放宽单项后的基础匹配，不申请新名额、不读画像或触发访问事件。 */
  public boolean exists(Query query) {
    query.validate();
    return mapper.exists(query, Bounds.of(query));
  }

  private static List<?> rows(Result<?> result) {
    if (result == null
        || !Boolean.TRUE.equals(result.getSuccess())
        || !(result.getData() instanceof List<?> list)) {
      throw new TurnFailure(503);
    }
    return list;
  }

  private Selection original(Query q) {
    ShopSearchDTO dto = new ShopSearchDTO();
    dto.setTypeId(q.typeId());
    dto.setKeyword(q.keyword());
    dto.setArea(q.area());
    dto.setMaxPrice(q.maxPrice());
    dto.setMinScore(q.minScore());
    dto.setSort(q.order());
    dto.setX(q.x());
    dto.setY(q.y());
    dto.setPage(q.page());
    dto.setSize(q.size());
    Result<?> result = shops.searchShops(dto);
    List<Shop> selected = rows(result).stream().map(Shop.class::cast).toList();
    return new Selection(selected, Map.of(), result.getTotal() > (long) q.page() * q.size());
  }

  private Selection filtered(Query q, long user) {
    List<Long> preferred = q.mayPersonalize() ? preferences(user) : List.of();
    Bounds bounds = Bounds.of(q);
    int offset = (q.page() - 1) * q.size();
    List<Shop> selected = mapper.filtered(offset, q, bounds, q.order(), preferred);
    Map<Long, String> reasons = new HashMap<>();
    for (Shop shop : selected) {
      if (preferred.contains(shop.getTypeId())) {
        reasons.put(shop.getId(), "常看品类");
      }
    }
    boolean more = selected.size() == q.size() && mapper.count(q, bounds) > offset + q.size();
    return new Selection(selected, reasons, more);
  }

  /** profile 按分数倒序返回。仅取前五类顺序用于分页前排序，不将分数传递给其他层。 */
  private List<Long> preferences(long user) {
    try {
      var result = interests.profile(user, System.currentTimeMillis(), false);
      if (!Boolean.TRUE.equals(result.getSuccess())
          || !(result.getData().get("interests") instanceof List<?> interests)) {
        return List.of();
      }
      List<Long> ranked = new ArrayList<>();
      for (Object item : interests) {
        if (item instanceof Map<?, ?> row
            && row.get("type_id") instanceof Number type
            && type.longValue() > 0
            && row.get("score") instanceof Number score
            && Double.isFinite(score.doubleValue())
            && score.doubleValue() > 0
            && !ranked.contains(type.longValue())) {
          ranked.add(type.longValue());
          if (ranked.size() == 5) {
            break;
          }
        }
      }
      return ranked;
    } catch (RuntimeException unavailable) {
      return List.of();
    }
  }

  private Selection ranking(Query q, long user) {
    long now = System.currentTimeMillis();
    // 原推荐服务内部已经读取一次画像。无授权时传 null，异常时最多尝试一次匿名推荐。
    Result<List<Map<String, Object>>> result = null;
    if (q.mayPersonalize()) {
      try {
        result = recommendations.recommend(user, null, null, 20, now);
      } catch (RuntimeException unavailable) {
        result = null;
      }
    }
    boolean withIdentity =
        result != null && Boolean.TRUE.equals(result.getSuccess()) && result.getData() != null;
    if (!withIdentity) {
      result = recommendations.recommend(null, null, null, 20, now);
    }
    rows(result);
    List<Map<String, Object>> ranked = result.getData();
    int start = Math.min(ranked.size(), (q.page() - 1) * q.size());
    int end = Math.min(ranked.size(), start + q.size());
    List<Shop> selected = new ArrayList<>();
    Map<Long, String> reasons = new HashMap<>();
    for (var row : ranked.subList(start, end)) {
      Shop shop =
          new Shop()
              .setId(((Number) row.get("id")).longValue())
              .setTypeId(((Number) row.get("type_id")).longValue())
              .setName((String) row.get("name"))
              .setScore(((Number) row.get("score")).intValue())
              .setSold(((Number) row.get("sold")).intValue())
              .setAddress((String) row.get("address"))
              .setArea((String) row.get("area"));
      selected.add(shop);
      String reason = String.valueOf(row.get("reason"));
      // 有登录身份仍可能没有画像。原服务仅在兴趣得分为正且贡献最大时给出常看品类。
      if ((withIdentity && reason.equals("常看品类"))
          || reason.equals("近七天热门")
          || reason.equals("人气店铺")) {
        reasons.put(shop.getId(), reason);
      }
    }
    return new Selection(selected, reasons, end < ranked.size());
  }

  private static Map<Long, Shop> byId(List<?> items) {
    Map<Long, Shop> map = new HashMap<>();
    for (Object row : items) {
      if (!(row instanceof Shop shop)
          || shop.getId() == null
          || map.put(shop.getId(), shop) != null) {
        // 不能用重复或非门店行替代已展示的序号，交由上层提示名单已变化。
        return Map.of();
      }
    }
    return map;
  }

  private Page hydrate(Query q, Selection selection) {
    List<Long> ids = selection.shops().stream().map(Shop::getId).toList();
    if (ids.isEmpty()) {
      return new Page(List.of(), selection.more(), false, false);
    }
    if (ids.size() > q.size() || new HashSet<>(ids).size() != ids.size()) {
      return new Page(List.of(), selection.more(), false, true);
    }
    Map<Long, Shop> details = byId(rows(shops.queryShopsByIds(ids)));
    Map<Long, Shop> eligible = q.recommend() ? byId(mapper.eligible(ids)) : Map.of();
    if (!ids.containsAll(details.keySet()) || !ids.containsAll(eligible.keySet())) {
      return new Page(List.of(), selection.more(), false, true);
    }
    List<Item> items = new ArrayList<>();
    boolean personal = false;
    for (Shop candidate : selection.shops()) {
      Shop s = details.get(candidate.getId());
      if (!matches(candidate, s, q.unconstrained())
          || q.recommend() && !matches(eligible.get(candidate.getId()), s, false)) {
        continue;
      }
      String reason = selection.reasons().get(s.getId());
      personal |= "常看品类".equals(reason);
      boolean point =
          s.getX() != null
              && s.getY() != null
              && Math.abs(s.getX()) <= 180
              && Math.abs(s.getY()) <= 90;
      items.add(
          new Item(
              s.getId().toString(),
              s.getName(),
              s.getTypeId().toString(),
              s.getArea(),
              s.getAddress(),
              s.getAvgPrice(),
              s.getScore(),
              point ? s.getX() : null,
              point ? s.getY() : null,
              point && q.x() != null ? distance(q, s) : null,
              reason,
              s.getOpenHours()));
    }
    return new Page(items, selection.more(), personal, items.size() != ids.size());
  }

  // 原推荐榜未返回单价与坐标。这两项在详情回填和资格复查之间核对。
  private static boolean matches(Shop before, Shop after, boolean ranking) {
    return before != null
        && after != null
        && after.getName() != null
        && !after.getName().isBlank()
        && Objects.equals(before.getTypeId(), after.getTypeId())
        && Objects.equals(before.getName(), after.getName())
        && Objects.equals(before.getArea(), after.getArea())
        && Objects.equals(before.getAddress(), after.getAddress())
        && Objects.equals(before.getScore(), after.getScore())
        && Objects.equals(before.getSold(), after.getSold())
        && (ranking
            || Objects.equals(before.getX(), after.getX())
                && Objects.equals(before.getY(), after.getY())
                && Objects.equals(before.getAvgPrice(), after.getAvgPrice()));
  }

  private static double distance(Query q, Shop s) {
    double meters = metersBetween(q.x(), q.y(), s.getX(), s.getY());
    int radius = q.radiusMeters() == null ? 5000 : q.radiusMeters();
    // SQL 的反正弦与展示的反正切在边界上可能有亚微米级误差，不改变筛选结果。
    return Math.abs(meters - radius) <= 1e-7 ? radius : meters;
  }

  private static double metersBetween(double x, double y, double targetX, double targetY) {
    double lat = Math.toRadians(y);
    double other = Math.toRadians(targetY);
    double a =
        Math.pow(Math.sin((other - lat) / 2), 2)
            + Math.cos(lat)
                * Math.cos(other)
                * Math.pow(Math.sin(Math.toRadians(targetX - x) / 2), 2);
    a = Math.min(1, Math.max(0, a));
    return 6371000.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  }
}
