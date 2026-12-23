package com.citylens.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.tools.DiscoveryMapper;
import com.citylens.agent.tools.ShopDiscovery;
import com.citylens.agent.tools.ShopDiscovery.Item;
import com.citylens.agent.tools.ShopDiscovery.Query;
import com.citylens.dto.Result;
import com.citylens.dto.ShopSearchDTO;
import com.citylens.entity.Shop;
import com.citylens.entity.ShopType;
import com.citylens.service.IInterestService;
import com.citylens.service.IRecommendationService;
import com.citylens.service.IShopService;
import com.citylens.service.IShopTypeService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AgentDiscoveryTest {
  private final IShopTypeService types = mock(IShopTypeService.class);
  private final IShopService shops = mock(IShopService.class);
  private final IRecommendationService recommendations = mock(IRecommendationService.class);
  private final IInterestService interests = mock(IInterestService.class);
  private final DiscoveryMapper mapper = mock(DiscoveryMapper.class);
  private final ShopDiscovery discovery =
      new ShopDiscovery(types, shops, recommendations, interests, mapper);

  private static Shop shop(long id) {
    return new Shop()
        .setId(id)
        .setTypeId(1L)
        .setName("火锅" + id)
        .setAvgPrice(86L)
        .setScore(45)
        .setArea("城西")
        .setAddress("学府路")
        .setSold(12)
        .setX(120.0)
        .setY(30.0);
  }

  private static Query free(boolean approved) {
    return new Query(null, null, null, null, null, null, null, null, null, true, approved, 1, 3);
  }

  @Test
  void uniqueCategoryOnlyAndNoGuessOnInvalidOrAmbiguousNames() {
    assertNull(discovery.typeId(null));
    assertNull(discovery.typeId("  "));
    assertNull(discovery.typeId("店".repeat(65)));
    verifyNoInteractions(types);
    ShopType food = new ShopType().setId(1L).setName("美食");
    ShopType duplicate = new ShopType().setId(3L).setName("美食");
    when(types.queryTypeList())
        .thenReturn(
            Result.ok(List.of(food)), Result.ok(List.of(food, duplicate)), Result.ok(List.of()));
    assertEquals(1L, discovery.typeId(" 美食 "));
    assertNull(discovery.typeId("美食"));
    assertNull(discovery.typeId("美食"));
    verifyNoInteractions(shops, recommendations, interests, mapper);
  }

  @Test
  void rejectInvalidOrMissingInputsBeforeAccessingTheDatabase() {
    List<Query> invalid =
        List.of(
            new Query(null, null, null, null, null, null, null, null, null, false, false, 1, 3),
            new Query(0L, null, null, null, null, null, null, null, null, true, false, 1, 3),
            new Query(1L, "%", null, null, null, null, null, null, null, true, false, 1, 3),
            new Query(1L, null, " ", null, null, null, null, null, null, true, false, 1, 3),
            new Query(1L, null, null, -1L, null, null, null, null, null, true, false, 1, 3),
            new Query(1L, null, null, null, 51, null, null, null, null, true, false, 1, 3),
            new Query(1L, null, null, null, null, 0, null, 1.0, 1.0, true, false, 1, 3),
            new Query(1L, null, null, null, null, 5001, null, 1.0, 1.0, true, false, 1, 3),
            new Query(1L, null, null, null, null, 500, null, null, null, true, false, 1, 3),
            new Query(1L, null, null, null, null, null, "distance", null, null, true, false, 1, 3),
            new Query(
                1L, null, null, null, null, null, "price desc", null, null, true, false, 1, 3),
            new Query(1L, null, null, null, null, null, null, 0.0, null, true, false, 1, 3),
            new Query(1L, null, null, null, null, null, null, Double.NaN, 0.0, true, false, 1, 3),
            new Query(1L, null, null, null, null, null, null, 181.0, 0.0, true, false, 1, 3),
            new Query(1L, null, null, null, null, null, null, 0.0, -91.0, true, false, 1, 3),
            new Query(1L, null, null, null, null, null, null, null, null, true, false, 0, 3),
            new Query(1L, null, null, null, null, null, null, null, null, true, false, 1, 21));
    for (Query q : invalid) {
      assertEquals(400, assertThrows(TurnFailure.class, () -> discovery.find(71, q)).status());
    }
    assertThrows(TurnFailure.class, () -> discovery.find(0, free(true)));
    verifyNoInteractions(types, shops, recommendations, interests, mapper);
  }

  @Test
  void directedSearchReusesTheOriginalUnitsThenRestoresTheRequestedOrderWithoutVisits() {
    var q = new Query(1L, "火锅", "城西", 120L, 45, 5000, "price", 120.0, 30.0, false, true, 2, 3);
    assertFalse(q.toString().contains("120.0"));
    List<Long> order = List.of(9L, 1L, 8L);
    when(shops.searchShops(any())).thenReturn(Result.ok(List.of(shop(9), shop(1), shop(8)), 7L));
    when(shops.queryShopsByIds(order)).thenReturn(Result.ok(List.of(shop(1), shop(8), shop(9))));
    var result = discovery.find(71, q);
    assertEquals(List.of("9", "1", "8"), result.items().stream().map(Item::id).toList());
    assertTrue(result.hasMore());
    assertFalse(result.changed());
    assertFalse(result.personalized());
    ArgumentCaptor<ShopSearchDTO> args = ArgumentCaptor.forClass(ShopSearchDTO.class);
    verify(shops).searchShops(args.capture());
    var filter = args.getValue();
    assertEquals(120L, filter.getMaxPrice());
    assertEquals(45, filter.getMinScore());
    assertEquals(1L, filter.getTypeId());
    assertEquals("火锅", filter.getKeyword());
    assertEquals("城西", filter.getArea());
    assertEquals("price", filter.getSort());
    assertEquals(120.0, filter.getX());
    assertEquals(30.0, filter.getY());
    assertEquals(2, filter.getPage());
    assertEquals(3, filter.getSize());
    assertNull(filter.getHasVoucher());
    verify(shops).queryShopsByIds(order);
    verifyNoMoreInteractions(shops);
    verifyNoInteractions(recommendations, interests, mapper);
  }

  @Test
  void staleMissingAndNoLongerEligibleCandidatesCannotTakeTheOldOrdinal() {
    var q = new Query(1L, null, null, 120L, 45, null, "price", null, null, true, true, 1, 5);
    List<Long> ids = List.of(1L, 2L, 3L, 4L);
    when(mapper.filtered(0, q, null, "price", List.of()))
        .thenReturn(List.of(shop(1), shop(2), shop(3), shop(4)));
    when(shops.queryShopsByIds(ids))
        .thenReturn(Result.ok(List.of(shop(4), shop(2), shop(1).setAvgPrice(180L))));
    when(mapper.eligible(ids)).thenReturn(List.of(shop(4), shop(1).setAvgPrice(180L)));
    var result = discovery.find(71, q);
    assertEquals(List.of("4"), result.items().stream().map(Item::id).toList());
    assertTrue(result.changed());
    assertFalse(result.hasMore());
    verify(shops).queryShopsByIds(ids);
    verifyNoMoreInteractions(shops);
    verifyNoInteractions(recommendations, interests);
  }

  @Test
  void unapprovedOrDistanceOnlyQueriesNeverFetchAProfile() {
    when(recommendations.recommend(isNull(), isNull(), isNull(), eq(20), anyLong()))
        .thenReturn(Result.ok(List.of()));
    assertFalse(discovery.find(71, free(false)).personalized());
    verify(recommendations).recommend(isNull(), isNull(), isNull(), eq(20), anyLong());
    var distance =
        new Query(null, null, null, null, null, 500, "distance", 1.0, 2.0, true, true, 1, 3);
    var anonymous =
        new Query(null, null, "城西", null, null, null, null, null, null, true, false, 1, 3);
    var singleType =
        new Query(1L, "火锅", null, null, null, null, null, null, null, true, true, 1, 3);
    for (Query q : List.of(distance, anonymous, singleType)) {
      assertFalse(discovery.find(71, q).personalized());
    }
    verify(mapper).filtered(eq(0), eq(distance), any(), eq("distance"), eq(List.of()));
    verifyNoMoreInteractions(recommendations);
    verifyNoInteractions(interests, shops);
  }

  @Test
  void strictProfileIsReadForThisUserOnceAndFailureFallsBackWithoutAClaim() {
    var query =
        new Query(null, null, "城西", null, null, null, "default", null, null, true, true, 1, 3);
    when(interests.profile(eq(71L), anyLong(), eq(false))).thenThrow(new IllegalStateException());
    when(mapper.filtered(0, query, null, "score", List.of())).thenReturn(List.of(shop(1)));
    when(shops.queryShopsByIds(List.of(1L))).thenReturn(Result.ok(List.of(shop(1))));
    when(mapper.eligible(List.of(1L))).thenReturn(List.of(shop(1)));
    var result = discovery.find(71, query);
    assertFalse(result.personalized());
    assertNull(result.items().getFirst().reason());
    verify(interests).profile(eq(71L), anyLong(), eq(false));
    verifyNoMoreInteractions(interests);
    verifyNoInteractions(recommendations);
  }

  @Test
  void emptyOrInvalidProfileCannotSupplyPersonalizedReasons() {
    var q = new Query(null, null, "城西", null, null, null, "default", null, null, true, true, 1, 3);
    var invalid =
        List.of(
            Map.of("type_id", 1L, "score", 0.0),
            Map.of("type_id", 1L, "score", Double.NaN),
            Map.of("type_id", 1L, "score", -1.0));
    when(interests.profile(eq(71L), anyLong(), eq(false)))
        .thenReturn(Result.ok(Map.of("interests", invalid)));
    when(mapper.filtered(0, q, null, "score", List.of())).thenReturn(List.of(shop(1)));
    when(shops.queryShopsByIds(List.of(1L))).thenReturn(Result.ok(List.of(shop(1))));
    when(mapper.eligible(List.of(1L))).thenReturn(List.of(shop(1)));
    var result = discovery.find(71, q);
    assertFalse(result.personalized());
    assertNull(result.items().getFirst().reason());
    verify(interests).profile(eq(71L), anyLong(), eq(false));
    verifyNoMoreInteractions(interests);
  }

  @Test
  void originalRankingReadsItsOwnProfileAndHasOneAnonymousFallback() {
    when(recommendations.recommend(eq(71L), isNull(), isNull(), eq(20), anyLong()))
        .thenThrow(new IllegalStateException());
    when(recommendations.recommend(isNull(), isNull(), isNull(), eq(20), anyLong()))
        .thenReturn(
            Result.ok(
                List.of(
                    Map.of(
                        "id", 3L, "type_id", 1L, "name", "火锅3", "area", "城西", "address", "学府路",
                        "sold", 12, "score", 45, "reason", "人气店铺"))));
    when(shops.queryShopsByIds(List.of(3L))).thenReturn(Result.ok(List.of(shop(3))));
    when(mapper.eligible(List.of(3L))).thenReturn(List.of(shop(3)));
    var result = discovery.find(71, free(true));
    assertFalse(result.personalized());
    assertEquals("人气店铺", result.items().getFirst().reason());
    verify(recommendations).recommend(eq(71L), isNull(), isNull(), eq(20), anyLong());
    verify(recommendations).recommend(isNull(), isNull(), isNull(), eq(20), anyLong());
    verifyNoMoreInteractions(recommendations);
    verifyNoInteractions(interests);
  }
}
