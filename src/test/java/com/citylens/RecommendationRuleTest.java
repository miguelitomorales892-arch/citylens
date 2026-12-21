package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citylens.dto.Result;
import com.citylens.mapper.RecommendationMapper;
import com.citylens.service.IInterestService;
import com.citylens.service.impl.RecommendationServiceImpl;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 固定评估时间、画像和候选店铺，直接验证实际打分与重排逻辑，无需启动 Spring 或数据库。 */
class RecommendationRuleTest {
  private static final long USER = 71L;
  private static final long AS_OF = 1_800_000_000_000L;
  // 服务层按近七天查询，SQL 结束时间是排他上界，需多传一毫秒才能包含评估时刻。
  private static final long START = AS_OF - 604_800_000L;
  private final IInterestService interests = mock(IInterestService.class);
  private final RecommendationMapper shops = mock(RecommendationMapper.class);
  private final RecommendationServiceImpl service = new RecommendationServiceImpl(interests, shops);

  @Test
  void normalizedScoresExplainInterestDistanceAndPopularity() {
    Map<String, Object> profile =
        Map.of(
            "interests",
            List.of(Map.of("type_id", 1L, "score", 10), Map.of("type_id", 2L, "score", 5)));
    when(interests.profile(USER, AS_OF, false)).thenReturn(Result.ok(profile));
    // 故意按与预期相反的顺序返回，避免候选本身已经排好而掩盖服务层漏排序。
    when(shops.candidates(List.of(1L, 2L), 120.0, 30.0, START, AS_OF + 1))
        .thenReturn(
            List.of(
                Map.of("id", 33L, "type_id", 3L, "distance_m", 3000, "heat", 10),
                Map.of("id", 22L, "type_id", 2L, "distance_m", 0, "heat", 0),
                Map.of("id", 11L, "type_id", 1L, "distance_m", 1000, "heat", 5)));

    var result = service.recommend(USER, 120.0, 30.0, 3, AS_OF);
    assertTrue(result.getSuccess());
    var rows = result.getData();
    assertEquals(3, rows.size());
    // 11 号得分 0.5 + 0.15 + 0.1，22 号得分 0.25 + 0.3，33 号得分 0.075 + 0.2。
    // 用手算常量对照，避免在测试中复制同一段评分实现。
    assertShop(rows.get(0), 11L, 0.75, "常看品类");
    assertShop(rows.get(1), 22L, 0.55, "距离较近");
    assertShop(rows.get(2), 33L, 0.275, "近七天热门");
  }

  @Test
  void coldStartBreaksTiesBySalesThenIdAndPromotesAnotherCategory() {
    // 不提供坐标时没有距离加分，所有热度都为零也不能出现 NaN。三家同类店中最低的一家
    // 让位给另一品类，增加展示名额后仍能从候补中补回，不能直接丢掉第三家。
    when(shops.candidates(List.of(), null, null, START, AS_OF + 1))
        .thenReturn(
            List.of(
                Map.of("id", 3L, "type_id", 1L, "sold", 9, "heat", 0),
                Map.of("id", 2L, "type_id", 1L, "sold", 8, "heat", 0),
                Map.of("id", 1L, "type_id", 1L, "sold", 9, "heat", 0),
                Map.of("id", 4L, "type_id", 2L, "sold", 1, "heat", 0)));
    var shortList = service.recommend(null, null, null, 3, AS_OF).getData();
    assertEquals(List.of(1L, 3L, 4L), shortList.stream().map(row -> row.get("id")).toList());
    var full = service.recommend(null, null, null, 20, AS_OF).getData();
    assertEquals(List.of(1L, 3L, 4L, 2L), full.stream().map(row -> row.get("id")).toList());
    assertShop(full.getFirst(), 1L, 0.0, "人气店铺");
    verifyNoInteractions(interests);
  }

  @Test
  void emptyProfileAndNoCandidatesReturnAnEmptyListAtValidBoundaries() {
    when(interests.profile(USER, AS_OF, false))
        .thenReturn(Result.ok(Map.of("interests", List.of())));
    when(shops.candidates(List.of(), -180.0, 90.0, START, AS_OF + 1)).thenReturn(List.of());
    var result = service.recommend(USER, -180.0, 90.0, 1, AS_OF);
    assertTrue(result.getSuccess());
    assertEquals(List.of(), result.getData());
  }

  @Test
  void invalidCoordinatesLimitsAndTimesAreRejectedBeforeLoadingAnyData() {
    // 半对坐标、非有限值、越界值和结束时间加一溢出都不能进入候选 SQL。
    assertFalse(service.recommend(USER, 120.0, null, 1, AS_OF).getSuccess());
    assertFalse(service.recommend(USER, 181.0, 30.0, 1, AS_OF).getSuccess());
    assertFalse(service.recommend(USER, 120.0, -91.0, 1, AS_OF).getSuccess());
    assertFalse(service.recommend(USER, Double.NaN, 30.0, 1, AS_OF).getSuccess());
    assertFalse(service.recommend(USER, 120.0, Double.POSITIVE_INFINITY, 1, AS_OF).getSuccess());
    assertFalse(service.recommend(USER, null, null, 0, AS_OF).getSuccess());
    assertFalse(service.recommend(USER, null, null, 21, AS_OF).getSuccess());
    assertFalse(service.recommend(USER, null, null, 1, 0).getSuccess());
    assertFalse(service.recommend(USER, null, null, 1, Long.MAX_VALUE).getSuccess());
    verifyNoInteractions(interests, shops);
  }

  private static void assertShop(Map<String, Object> row, long id, double score, String reason) {
    assertEquals(id, ((Number) row.get("id")).longValue());
    assertEquals(score, ((Number) row.get("rank_score")).doubleValue(), 1e-12);
    assertEquals(reason, row.get("reason"));
  }
}
