package com.citylens.agent.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.citylens.agent.client.NoteClient;
import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.TurnReply.Grants;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.dto.TurnRequest.Location;
import com.citylens.agent.notes.NoteReview;
import com.citylens.agent.orchestration.ShopConversation.View;
import com.citylens.agent.session.TurnStore.Receipt;
import com.citylens.agent.tools.AgentOrderQuota;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.agent.tools.DiscoveryMapper;
import com.citylens.agent.tools.ShopDiscovery;
import com.citylens.agent.tools.VoucherTools;
import com.citylens.dto.Result;
import com.citylens.entity.Shop;
import com.citylens.entity.ShopType;
import com.citylens.entity.Voucher;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IInterestService;
import com.citylens.service.IRecommendationService;
import com.citylens.service.IShopService;
import com.citylens.service.IShopTypeService;
import com.citylens.service.IVoucherOrderService;
import com.citylens.service.IVoucherService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ShopComparisonTest {
  private static final String SOURCE = "a".repeat(32);
  private static final String QUESTION = "对比第3家和第1家";
  private static final String RULE = "V1：全时段全单抵扣，单张使用，不叠加，可补差，无附加费";
  private static final List<Long> IDS = List.of(840001L, 840002L, 840003L);
  private final IShopService stores = mock(IShopService.class);
  private final DiscoveryMapper mapper = mock(DiscoveryMapper.class);
  private final IShopTypeService types = mock(IShopTypeService.class);
  private final IVoucherOrderService wallet = mock(IVoucherOrderService.class);
  private final IVoucherService coupons = mock(IVoucherService.class);
  private final NoteClient client = mock(NoteClient.class);
  private final ShopDiscovery discovery =
      new ShopDiscovery(
          types, stores, mock(IRecommendationService.class), mock(IInterestService.class), mapper);
  private final AgentReadTools tools;
  private final VoucherTools vouchers = new VoucherTools(coupons, wallet);
  private final NoteReview notes = new NoteReview(client, "i6");
  private final ShopConversation shops;
  private final Shop a = shop(1, 85L, 45);
  private final Shop b = shop(2, 50L, 45);
  private final Shop c = shop(3, null, 42);

  ShopComparisonTest() {
    var limits = mock(RateLimiter.class);
    when(limits.allow(anyString(), anyInt(), anyLong())).thenReturn(true);
    tools =
        new AgentReadTools(
            types, wallet, limits, mock(AgentOrderQuota.class), new SimpleMeterRegistry());
    shops = new ShopConversation(discovery, tools, vouchers, notes);
    when(types.queryTypeList())
        .thenReturn(Result.ok(List.of(new ShopType().setId(1L).setName("美食"))));
    when(stores.searchShops(any())).thenReturn(Result.ok(List.of(a, b, c), 3L));
    when(stores.queryShopsByIds(IDS)).thenReturn(Result.ok(List.of(c, a, b)));
  }

  private static Shop shop(int i, Long price, int score) {
    return new Shop()
        .setId(840000L + i)
        .setTypeId(1L)
        .setName("门店" + i)
        .setAvgPrice(price)
        .setScore(score)
        .setArea("城西")
        .setAddress("街道")
        .setSold(10)
        .setX(120.0 + i * .001)
        .setY(30.0)
        .setOpenHours("08:00-23:00");
  }

  private static Voucher voucher(long id, long shop, String name, long pay, long face) {
    return new Voucher()
        .setId(id)
        .setShopId(shop)
        .setTitle(name)
        .setRules(RULE)
        .setStatus(1)
        .setType(0)
        .setOrderable(true)
        .setPayValue(pay)
        .setActualValue(face);
  }

  private static Receipt receipt(View view, boolean location) {
    return new Receipt(
        "execute",
        view == null ? SOURCE : "b".repeat(32),
        "s",
        3,
        "",
        new Grants(location, false),
        "",
        view == null ? "" : view.conditions(),
        view == null ? "" : view.references());
  }

  private static TurnRequest input(String text, String version, Location point) {
    return new TurnRequest("t", "s", 3, "message", "", text, version, point);
  }

  private View first() {
    return shops.answer(
        "7",
        receipt(null, false),
        input("美食", "", null),
        new ShopPlan(
            "discover",
            Map.of("category", "美食", "visitTime", "21:00", "maxPrice", 100),
            Set.of(),
            3));
  }

  private View compare(View prior, String text) {
    assertEquals("compare_shops", ShopConversation.command(text));
    return shops.answer(
        "7", receipt(prior, false), input(text, SOURCE, null), ShopPlan.result("compare_shops"));
  }

  @Test
  void rechecksInOneBatchKeepsMapAndSingleSelectionAndOnlyUsesFreshAuthorizedLocation() {
    var first = first();
    var selected =
        shops.answer(
            "7", receipt(first, false), input("第二家", SOURCE, null), ShopPlan.result("reference"));
    clearInvocations(stores);
    var req = input(QUESTION, SOURCE, new Location(120.001, 30.0));
    var result = shops.answer("7", receipt(selected, true), req, ShopPlan.result("compare_shops"));
    assertEquals(
        List.of("840003", "840001"),
        result.comparison().rows().stream().map(r -> r.shopId()).toList());
    assertEquals(List.of(3, 1), result.comparison().rows().stream().map(r -> r.ordinal()).toList());
    assertEquals(List.of("840001", "840002", "840003"), result.listing().ids());
    assertEquals("840002", result.listing().selected());
    assertEquals(SOURCE, result.listing().version());
    assertEquals(first.filters(), result.filters());
    assertTrue(result.cards().getFirst().hours().contains("21:00"));
    assertEquals(0.0, result.cards().getFirst().distanceMeters(), 0.01);
    assertTrue(result.cards().getLast().distanceMeters() > 150);
    assertFalse(result.references().contains("120.001"));
    assertFalse(result.references().contains("门店"));
    verify(stores).searchShops(any());
    verify(stores).queryShopsByIds(IDS);
    verifyNoMoreInteractions(stores);
    verifyNoInteractions(wallet, client, coupons, mapper);
    var denied = shops.answer("7", receipt(selected, false), req, ShopPlan.result("compare_shops"));
    assertTrue(denied.cards().stream().allMatch(r -> r.distanceMeters() == null));
    assertTrue(denied.text().contains("定位"));
  }

  @Test
  void tiesAndMissingValuesDoNotInventASingleBestShop() {
    var result = compare(first(), "对比第1家、第2家和第3家");
    assertEquals(3, result.comparison().rows().size());
    assertTrue(result.text().contains("并列"));
    assertTrue(result.text().contains("人均"));
    assertTrue(result.text().contains("未知") || result.text().contains("缺"));
    var group = compare(first(), "第一家和第三家，哪家更适合四人聚餐？");
    assertEquals(34000L, group.comparison().rows().getFirst().estimatedCents());
    assertNull(group.comparison().rows().getLast().estimatedCents());
    assertNull(group.comparison().billCents());
    assertTrue(group.text().contains("估算"));
    verifyNoInteractions(wallet, coupons);
  }

  @Test
  void onlyKnownOpenFreshPurchaseOffersOnSameBillCanBeCompared() {
    var a1 = voucher(841001, 840001, "A券", 8900, 10000);
    var a2 = voucher(841002, 840001, "B券", 16900, 20000);
    var free = voucher(841003, 840002, "免费券", 0, 1000);
    when(coupons.queryVoucherBatch(any())).thenReturn(Result.ok(List.of(free, a1, a2)));
    var result = compare(first(), "对比第1家和第2家，整单200元，哪家用券更省");
    var comparison = result.comparison();
    assertEquals(20000L, comparison.billCents());
    assertEquals("841002", comparison.rows().getFirst().offer().id());
    assertEquals(16900L, comparison.rows().getFirst().offer().spendCents());
    assertEquals(19000L, comparison.rows().getLast().offer().topUpCents());
    assertEquals(19000L, comparison.rows().getLast().offer().spendCents());
    assertTrue(result.text().contains("21元"));
    assertTrue(result.text().contains("新购"));
    assertTrue(result.text().contains("未核实本人"));
    assertFalse(result.references().contains("B券"));
    verify(coupons).queryVoucherBatch(List.of(840001L, 840002L));
    verifyNoInteractions(wallet, client);
    assertEquals("", result.orderReference());
  }

  @Test
  void noAmountUnknownOrExpiredTermsCannotBecomeCheapest() {
    var first = first();
    var missing = compare(first, "对比第1家和第2家，哪家用券更省");
    assertTrue(missing.text().contains("整单"));
    verifyNoInteractions(coupons, wallet);
    var expired = voucher(841005, 840002, "过期券", 4900, 10000).setRules(RULE + "，有效期至2020-01-01");
    var drift = voucher(841001, 840001, "A券", 8900, 10000).setRules("新规则");
    when(coupons.queryVoucherBatch(any())).thenReturn(Result.ok(List.of(expired, drift)));
    var result = compare(first, "对比第1家和第2家，整单200元，哪家用券更省");
    assertTrue(result.comparison().rows().stream().allMatch(r -> r.offer() == null));
    assertTrue(result.comparison().rows().getLast().discount().contains("期限"));
    assertFalse(result.text().contains("最省"));
    verifyNoInteractions(wallet);
  }

  @ParameterizedTest
  @ValueSource(strings = {"对比第1家和第1家", "对比第1家和第4家", "对比第1家、第2家、第3家和第4家"})
  void noFallbackToAnotherOrdinal(String question) {
    var result = compare(first(), question);
    assertNull(result.comparison());
    assertFalse("ok".equals(result.status()));
    verifyNoInteractions(coupons, client, wallet);
  }

  @Test
  void staleVersionStopsBeforeReadingAnything() {
    var prior = receipt(first(), false);
    clearInvocations(stores);
    for (String version : List.of("", "c".repeat(32))) {
      var result =
          shops.answer(
              "7", prior, input(QUESTION, version, null), ShopPlan.result("compare_shops"));
      assertNull(result.comparison());
      assertEquals("clarify", result.status());
    }
    verifyNoInteractions(stores, coupons, client, wallet);
  }

  @Test
  void neverSubstitutesDuplicateMissingOrReorderedShops() {
    var first = first();
    for (var rows : List.of(List.of(a, b, b), List.of(a, b), List.of(a, b, c, shop(4, 40L, 40)))) {
      when(stores.queryShopsByIds(IDS)).thenReturn(Result.ok(rows));
      assertNull(compare(first, QUESTION).comparison());
    }
    when(stores.queryShopsByIds(any())).thenReturn(Result.ok(List.of(a, b, c)));
    when(stores.searchShops(any())).thenReturn(Result.ok(List.of(b, a, c), 3L));
    assertNull(compare(first, QUESTION).comparison());
    verifyNoInteractions(coupons, client, wallet);
  }

  @Test
  void disabledComparisonAndAmbiguousNamesKeepTheRestOfThePage() {
    var first = first();
    var off = new ShopConversation(discovery, tools, vouchers, notes, true, true, false);
    var result =
        off.answer(
            "7",
            receipt(first, false),
            input(QUESTION, SOURCE, null),
            ShopPlan.result("compare_shops"));
    assertNull(result.comparison());
    assertEquals(3, result.cards().size());
    assertFalse(Boolean.TRUE.equals(result.reply("t", receipt(result, false)).comparisonEnabled()));
    c.setName(a.getName());
    assertNull(compare(first, QUESTION).comparison());
    verifyNoInteractions(coupons, client, wallet);
  }

  @Test
  void comparisonKeepsTheDayAndRejectsConflictingTimeWithoutRetrieval() {
    assertEquals("周末晚餐", ShopComparison.commonPeriod("周末", "晚餐"));
    assertEquals("工作日下午", ShopComparison.commonPeriod("下午", "工作日"));
    assertEquals("工作日晚餐", ShopComparison.commonPeriod("工作日晚餐", "晚餐"));
    assertNull(ShopComparison.commonPeriod("工作日晚餐", "周末"));
    assertNull(ShopComparison.commonPeriod("时段待核验", "晚餐"));
    var response = compare(first(), "第一家和第三家，下午哪家更安静");
    assertNull(response.comparison());
    assertEquals("partial", response.status());
    assertEquals(3, response.cards().size());
    assertTrue(response.text().contains("时段"));
    verifyNoInteractions(client, wallet, coupons);
  }

  @Test
  void originalVoucherFilterAndComparisonBillDoNotSharePricesOrReadAgain() {
    var firstVoucher = voucher(841002, 840001, "B券", 16900, 20000);
    var other = voucher(841003, 840002, "免费券", 0, 1000);
    when(coupons.queryVoucherBatch(any())).thenReturn(Result.ok(List.of(other, firstVoucher)));
    var source =
        shops.answer(
            "7",
            receipt(null, false),
            input("美食，有券", "", null),
            new ShopPlan(
                "discover", Map.of("category", "美食", "voucherNeed", "listed"), Set.of(), 3));
    assertEquals(2, source.cards().size());
    clearInvocations(coupons);
    var result = compare(source, "对比第1家和第2家，整单250元，哪家用券更省");
    assertEquals(source.filters(), result.filters());
    assertEquals(21900L, result.comparison().rows().getFirst().offer().spendCents());
    assertNull(result.cards().getFirst().vouchers().getFirst().spendCents());
    verify(coupons).queryVoucherBatch(IDS);
    verifyNoInteractions(wallet);
  }

  @Test
  void insufficientTimeRetainsBaseCardsButDoesNotStartOptionalBatchReads() {
    var prior = first();
    var reply =
        shops.answer(
            "7",
            receipt(prior, false),
            input("对比第1家和第2家，整单200元，哪家用券更省", SOURCE, null),
            ShopPlan.result("compare_shops"),
            System.nanoTime());
    assertNull(reply.comparison());
    assertEquals(prior.cards(), reply.cards());
    assertTrue(reply.text().contains("剩余时间"));
    verifyNoInteractions(coupons, wallet, client);
  }

  @Test
  void unavailableNotesKeepUsablePricesAndDoNotRetryOnReplay() {
    var question = "第一家和第三家，晚餐哪家更安静";
    var first = first();
    when(client.retrieve(anyString(), anyString(), anyString(), anyString(), any(), anyLong()))
        .thenThrow(new IllegalStateException());
    var result = compare(first, question);
    assertEquals("partial", result.status());
    assertEquals(3, result.cards().size());
    assertTrue(
        result.comparison().rows().stream()
            .allMatch(r -> r.evidence().getFirst().verdict().equals("incomplete")));
    var replay = shops.answer("7", receipt(result, false), null, ShopPlan.result("replay"));
    assertEquals(result.comparison(), replay.comparison());
    verify(client)
        .retrieve(
            anyString(),
            eq("s6"),
            eq("i6"),
            anyString(),
            eq(List.of("840001", "840003")),
            anyLong());
    verifyNoMoreInteractions(client);
    verifyNoInteractions(coupons, wallet);
  }
}
