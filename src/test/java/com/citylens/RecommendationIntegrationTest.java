package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.analytics.BehaviorEvent;
import com.citylens.dto.Result;
import com.citylens.entity.Shop;
import com.citylens.service.IBehaviorAggregationService;
import com.citylens.service.IRecommendationService;
import com.citylens.service.IShopService;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 使用模拟访问记录离线验证排序和指标计算，样本规模很小，不能据此推断线上推荐效果。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
@Transactional
class RecommendationIntegrationTest {
  private static final long AS_OF = Instant.parse("2025-06-01T08:00:00Z").toEpochMilli();
  private static final long DAY = Duration.ofDays(1).toMillis();
  private final long user = ThreadLocalRandom.current().nextLong(830000000000L, 890000000000L);

  @Autowired private JdbcTemplate jdbc;
  @Autowired private IShopService shops;
  @Autowired private IBehaviorAggregationService aggregation;
  @Autowired private IRecommendationService recommendations;

  @BeforeEach
  void isolate() {
    // 只有隔离测试库且已进入测试事务，才暂时隐藏演示门店。每个测试结束时由 Spring 统一回滚。
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
    jdbc.update("UPDATE tb_shop SET recommendable=0 WHERE recommendable=1");
  }

  private long shop(long type, double x, int sold) {
    Shop shop =
        new Shop()
            .setTypeId(type)
            .setName("推荐测试店铺")
            .setAddress("测试地址")
            .setImages("")
            .setX(x)
            .setY(31.0)
            .setSold(sold)
            .setComments(0)
            .setScore(45);
    assertTrue(shops.save(shop));
    return shop.getId();
  }

  private record Sample(long buyer, long history, long nextVisit) {}

  @Test
  void compareHitAtTwoAndCatalogCoverageOnTimeSeparatedSamples() {
    // 固定六家候选门店。甲、乙类各两家，第三类两家在最近七天内最热门。
    long a1 = shop(1, 121.01, 20);
    long a2 = shop(1, 121.02, 10);
    long b1 = shop(2, 121.03, 20);
    long b2 = shop(2, 121.04, 10);
    long c1 = shop(3, 121.05, 20);
    long c2 = shop(3, 121.06, 10);
    List<Sample> samples =
        List.of(
            new Sample(user, a2, a1),
            new Sample(user + 1, b2, b1),
            new Sample(user + 2, a1, a2),
            new Sample(user + 3, b1, c1));
    // 前八天的访问仍能体现兴趣，但不进入近七天热度。用独立账号制造热门候选，避免污染样本画像。
    for (Sample sample : samples) {
      visit(sample.buyer(), sample.history(), AS_OF - 8 * DAY);
    }
    visit(user + 10, c1, AS_OF - DAY);
    event(user + 10, c1, "ORDINARY", "ORDER", 123, AS_OF - DAY + 1);
    event(user + 10, c1, "ORDINARY", "PAID", 123, AS_OF - DAY + 2);
    visit(user + 11, c2, AS_OF - DAY);
    List<Map<String, Object>> popular = recommend(null, null, null, 2);
    assertEquals(List.of(c1, c2), ids(popular));
    assertEquals(9, number(popular.getFirst(), "heat"));
    assertEquals(1, number(popular.getLast(), "heat"));
    assertEquals(0.2, ((Number) popular.getFirst().get("rank_score")).doubleValue(), 0.000001);
    List<Map<String, Object>> personalized = recommend(user, null, null, 2);
    assertEquals(List.of(a1, a2), ids(personalized));
    assertEquals(1, number(personalized.getFirst(), "type_id"));
    assertEquals(0.5, ((Number) personalized.getFirst().get("rank_score")).doubleValue(), 0.000001);
    assertEquals(List.of(b1, b2), ids(recommend(user + 1, null, null, 2)));

    // 评估标签是截止时间之后真实写入的下一次访问。重查历史时不能拿未来访问更新画像或热门榜。
    for (Sample sample : samples) {
      visit(sample.buyer(), sample.nextVisit(), AS_OF + DAY);
    }
    assertEquals(popular, recommend(null, null, null, 2));
    int hits = 0;
    int baselineHits = 0;
    Set<Long> covered = new HashSet<>();
    Set<Long> baselineCovered = new HashSet<>();
    for (Sample sample : samples) {
      List<Long> ranked = ids(recommend(sample.buyer(), null, null, 2));
      List<Long> baseline = ids(recommend(null, null, null, 2));
      covered.addAll(ranked);
      baselineCovered.addAll(baseline);
      if (ranked.contains(sample.nextVisit())) {
        hits++;
      }
      if (baseline.contains(sample.nextVisit())) {
        baselineHits++;
      }
    }
    // Hit@2 按用户计算，四人中个性化命中三人，热门榜命中一人。覆盖率按推荐并集除以六家候选计算。
    assertEquals(0.75, hits / (double) samples.size());
    assertEquals(0.25, baselineHits / (double) samples.size());
    assertEquals(4.0 / 6, covered.size() / 6.0);
    assertEquals(2.0 / 6, baselineCovered.size() / 6.0);
  }

  @Test
  void coldStartUsesNearbyWhenLocatedAndPopularityWhenLocationIsAbsent() {
    long nearby = shop(1, 121.0, 1);
    long popular = shop(2, 121.30, 100);
    visit(user + 10, popular, AS_OF - DAY);
    // 新用户没有画像，不应借用他人偏好。拒绝定位时热度最高的店排首位，距离应缺省。
    List<Map<String, Object>> without = recommend(user, null, null, 2);
    assertEquals(List.of(popular, nearby), ids(without));
    assertEquals(ids(recommend(null, null, null, 2)), ids(without));
    assertNull(without.getFirst().get("distance_m"));
    List<Map<String, Object>> located = recommend(user, 121.0, 31.0, 2);
    assertEquals(nearby, number(located.getFirst(), "id"));
    assertEquals(0, number(located.getFirst(), "distance_m"));
    assertFalse(located.getFirst().get("reason").toString().isBlank());
    assertNotNull(located.getFirst().get("rank_score"));
    assertEquals(0.3, ((Number) located.getFirst().get("rank_score")).doubleValue(), 0.000001);
  }

  @Test
  void prioritizeTwoPerCategoryBeforeFillingTheRemainingSlots() {
    long a = shop(1, 121.0, 30);
    long b = shop(1, 121.0, 20);
    long c = shop(1, 121.0, 10);
    long d = shop(2, 121.0, 1);
    // 相同分数先按销量排序。首轮同类只优先给两席，另一品类得到展示后再回填第三家。
    assertEquals(List.of(a, b, d), ids(recommend(null, null, null, 3)));
    assertEquals(List.of(a, b, d, c), ids(recommend(null, null, null, 4)));
  }

  @Test
  void unavailableShopsNeverAppearEvenIfTheirHeatIsHighest() {
    assertTrue(recommend(null, null, null, 2).isEmpty());
    long hidden = shop(1, 121.0, 100);
    visit(user, hidden, AS_OF - DAY);
    assertEquals(1, jdbc.update("UPDATE tb_shop SET recommendable=0 WHERE id=?", hidden));
    assertTrue(recommend(user, 121.0, 31.0, 2).isEmpty());
  }

  private void visit(long buyer, long shop, long time) {
    event(buyer, shop, "SHOP", "VISIT", shop, time);
  }

  private void event(long buyer, long shop, String source, String action, long object, long time) {
    aggregation.accept(
        BehaviorEvent.current(
            UUID.randomUUID().toString(), shop, buyer, action, time, source, object, null));
  }

  private List<Map<String, Object>> recommend(Long buyer, Double x, Double y, int limit) {
    Result<List<Map<String, Object>>> result = recommendations.recommend(buyer, x, y, limit, AS_OF);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    List<Map<String, Object>> rows = result.getData();
    assertTrue(rows.size() <= limit);
    assertEquals(rows.size(), ids(rows).stream().distinct().count());
    return rows;
  }

  private List<Long> ids(List<Map<String, Object>> rows) {
    return rows.stream().map(row -> number(row, "id")).toList();
  }

  private long number(Map<String, Object> row, String field) {
    return ((Number) row.get(field)).longValue();
  }
}
