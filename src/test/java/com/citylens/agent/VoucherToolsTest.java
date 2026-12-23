package com.citylens.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.tools.VoucherTools;
import com.citylens.agent.tools.VoucherTools.Batch;
import com.citylens.agent.tools.VoucherTools.Offer;
import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import com.citylens.service.IVoucherOrderService;
import com.citylens.service.IVoucherService;
import com.citylens.utils.UserHolder;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class VoucherToolsTest {
  private static final Instant NOW = Instant.parse("2027-01-11T10:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
  private static final LocalDateTime AT = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
  private static final String RULE = "V1：全时段全单抵扣，单张使用，不叠加，可补差，无附加费";
  private static final long SHOP = 840001L;
  private static final long OTHER = 840002L;
  private final IVoucherService vouchers = mock(IVoucherService.class);
  private final IVoucherOrderService orders = mock(IVoucherOrderService.class);
  private final VoucherTools tools = new VoucherTools(vouchers, orders, CLOCK);

  private static Voucher a() {
    return new Voucher()
        .setId(841001L)
        .setShopId(SHOP)
        .setTitle("A券")
        .setRules(RULE)
        .setType(0)
        .setStatus(1)
        .setOrderable(true)
        .setPayValue(8900L)
        .setActualValue(10000L);
  }

  private static Voucher b() {
    return a().setId(841002L).setTitle("B券").setPayValue(16900L).setActualValue(20000L);
  }

  private static Voucher free() {
    return a().setId(841003L)
        .setShopId(OTHER)
        .setTitle("免费券")
        .setPayValue(0L)
        .setActualValue(1000L);
  }

  private static Voucher threshold() {
    return free()
        .setId(841004L)
        .setTitle("门槛券")
        .setPayValue(5900L)
        .setActualValue(10000L)
        .setRules(RULE + "，满300元可用");
  }

  private static Voucher timed(long id) {
    return a().setId(id)
        .setType(1)
        .setBeginTime(AT.minusHours(1))
        .setEndTime(AT.plusHours(1))
        .setStock(5);
  }

  private static VoucherOrder bought() {
    return new VoucherOrder()
        .setId(901L)
        .setUserId(7L)
        .setVoucherId(841002L)
        .setStatus(2)
        .setVoucherTypeSnapshot(0)
        .setShopIdSnapshot(SHOP)
        .setTitleSnapshot("B券")
        .setRulesSnapshot(RULE)
        .setPayValueSnapshot(16900L);
  }

  private static void login() {
    UserDTO user = new UserDTO();
    user.setId(7L);
    UserHolder.saveUser(user);
  }

  private void wallet(boolean held) {
    List<Map<String, Object>> items =
        held ? List.of(Map.of("voucher_id", 841002L, "order_id", "901", "status", 2)) : List.of();
    when(orders.queryMyOrders(1, true)).thenReturn(Result.ok(items, (long) items.size()));
  }

  @AfterEach
  void clear() {
    UserHolder.removeUser();
  }

  private List<Offer> query(long shop, Long bill, Voucher... rows) {
    when(vouchers.queryVoucherBatch(List.of(shop))).thenReturn(Result.ok(List.of(rows)));
    return tools.batch("7", List.of(shop), bill, false).byShop().get(shop);
  }

  @Test
  void rejectsBadScopeAndAmountsBeforeQuerying() {
    for (List<Long> ids :
        List.of(List.of(0L), Arrays.asList(1L, null), Collections.nCopies(21, 1L))) {
      assertThrows(TurnFailure.class, () -> tools.batch("7", ids, null, false));
    }
    assertThrows(TurnFailure.class, () -> tools.batch("7", List.of(SHOP), null, OTHER));
    assertThrows(TurnFailure.class, () -> tools.batch("7", List.of(SHOP, OTHER), null, true));
    for (Long bill : List.of(0L, -1L, Long.MAX_VALUE)) {
      assertThrows(TurnFailure.class, () -> tools.batch("7", List.of(SHOP), bill, false));
    }
    assertTrue(tools.batch("7", List.of(), null, false).byShop().isEmpty());
    verifyNoInteractions(vouchers, orders);
  }

  @Test
  void onePublicReadForTwentyShopsKeepsTheRequestedOrderAndEmptyStores() {
    List<Long> shops = LongStream.range(SHOP, SHOP + 20).boxed().toList();
    when(vouchers.queryVoucherBatch(shops)).thenReturn(Result.ok(List.of(free(), a(), b())));
    Batch page = tools.batch("7", shops, 25000L, false);
    assertEquals(shops, List.copyOf(page.byShop().keySet()));
    assertEquals(2, page.byShop().get(SHOP).size());
    assertTrue(page.byShop().get(shops.getLast()).isEmpty());
    assertFalse(page.incomplete());
    verify(vouchers).queryVoucherBatch(shops);
    verifyNoMoreInteractions(vouchers);
    verifyNoInteractions(orders);
  }

  @Test
  void reviewedJourneyVoucherIsBoundToItsOwnShopAndExactTerms() {
    Voucher reviewed = b().setId(831101L).setShopId(830101L);
    assertEquals(21900L, query(830101L, 25000L, reviewed).getFirst().spendCents());
    assertNull(query(SHOP, 25000L, reviewed.setShopId(SHOP)).getFirst().spendCents());
    assertNull(query(830101L, 25000L, b().setShopId(830101L)).getFirst().spendCents());
    reviewed.setShopId(830101L);
    assertNull(query(830101L, 25000L, reviewed.setRules("限堂食")).getFirst().spendCents());
    assertNull(
        query(830101L, 25000L, reviewed.setRules(RULE).setPayValue(1L)).getFirst().spendCents());
    verifyNoInteractions(orders);
  }

  @Test
  void twoSingleVoucherQuotesUseIntegersWithoutStacking() {
    List<Offer> offers = query(SHOP, 25000L, a(), b());
    assertEquals(List.of(23900L, 21900L), offers.stream().map(Offer::spendCents).toList());
    assertEquals(List.of(15000L, 5000L), offers.stream().map(Offer::topUpCents).toList());
    assertEquals(List.of(1100L, 3100L), offers.stream().map(Offer::savingCents).toList());
    for (Offer offer : offers) {
      assertEquals("1", offer.rulesVersion());
      assertEquals("open", offer.admission());
      assertEquals("yes", offer.applicability());
      assertEquals("unchecked", offer.ownership());
      assertEquals(NOW, offer.asOf());
    }
    assertEquals(23901L, query(SHOP, 25001L, a()).getFirst().spendCents());
    assertNull(query(SHOP, null, a()).getFirst().spendCents());
  }

  @Test
  void capsAtBillAndNeverTreatsNegativeSavingAsADiscount() {
    Offer cheap = query(OTHER, 300L, free()).getFirst();
    assertEquals(0L, cheap.spendCents());
    assertEquals(300L, cheap.savingCents());
    Offer loss = query(SHOP, 300L, a()).getFirst();
    assertEquals(0L, loss.topUpCents());
    assertEquals(-8600L, loss.savingCents());
  }

  @Test
  void freeThresholdAndExpiryAreSeparateFromAdmission() {
    Voucher threshold = threshold();
    Voucher expired =
        free()
            .setId(841005L)
            .setTitle("过期券")
            .setPayValue(4900L)
            .setActualValue(10000L)
            .setRules(RULE + "，有效期至2020-01-01");
    List<Offer> offers = query(OTHER, 25000L, free(), threshold, expired);
    assertEquals(24000L, offers.getFirst().spendCents());
    assertTrue(offers.get(1).useReason().contains("门槛"));
    assertTrue(offers.getLast().useReason().contains("期限"));
    for (Offer offer : offers.subList(1, 3)) {
      assertEquals("open", offer.admission());
      assertEquals("no", offer.applicability());
      assertNull(offer.spendCents());
    }
    assertEquals(25900L, query(OTHER, 30000L, threshold).getFirst().spendCents());
  }

  @Test
  void unknownVersionOrAnyDifferenceInTheAuditedRulePreventsCalculation() {
    for (Voucher row :
        List.of(
            a().setId(99L),
            a().setShopId(OTHER),
            a().setPayValue(8800L),
            a().setActualValue(11000L),
            a().setTitle("套餐"),
            a().setRules(null),
            a().setRules(RULE.replace("V1", "V2")),
            a().setRules(RULE + "，仅限堂食"),
            a().setRules("买锅底后可抵一份小食，最高10元"))) {
      Offer unknown = query(row.getShopId(), 25000L, row).getFirst();
      assertEquals("unknown", unknown.applicability());
      assertNull(unknown.rulesVersion());
      assertNull(unknown.spendCents());
    }
    List<Offer> mixed = query(SHOP, 25000L, a(), b().setRules("另有叠加规则"));
    assertEquals(23900L, mixed.getFirst().spendCents());
    assertNull(mixed.getLast().spendCents());
  }

  @Test
  void closedIntervalIncludesBothEndsButFalseAloneProvesNothing() {
    List<Offer> offers =
        query(
            SHOP,
            null,
            timed(1).setBeginTime(AT),
            timed(2).setEndTime(AT),
            timed(3).setOrderable(false),
            timed(4).setOrderable(false).setStock(0),
            timed(5).setOrderable(false).setBeginTime(AT.plusHours(1)).setEndTime(AT.plusHours(2)),
            timed(6).setOrderable(false).setEndTime(AT.minusMinutes(1)));
    assertEquals(
        List.of("open", "open", "unknown", "closed", "closed", "closed"),
        offers.stream().map(Offer::admission).toList());
    assertFalse(offers.get(2).admissionReason().contains("售罄"));
    assertTrue(offers.get(3).admissionReason().contains("库存"));
    assertTrue(offers.get(4).admissionReason().contains("19:00"));
    assertTrue(offers.get(5).admissionReason().contains("结束"));
  }

  @Test
  void contradictoryStockInvalidTimeOrUnverifiedClockNeverProvesOpening() {
    for (Voucher row :
        List.of(
            timed(1).setStock(0),
            timed(1).setStock(-1),
            timed(1).setBeginTime(null),
            timed(1).setEndTime(AT.minusHours(2)),
            timed(1).setBeginTime(AT.plusMinutes(1)),
            timed(1).setOrderable(null),
            timed(1).setOrderable(false).setStock(null))) {
      assertEquals("unknown", query(SHOP, null, row).getFirst().admission());
    }
    Clock other = Clock.fixed(NOW, ZoneId.of("Asia/Shanghai"));
    when(vouchers.queryVoucherBatch(List.of(SHOP))).thenReturn(Result.ok(List.of(timed(1))));
    var result = new VoucherTools(vouchers, orders, other).batch("7", List.of(SHOP), null, false);
    assertEquals("unknown", result.byShop().get(SHOP).getFirst().admission());
  }

  @Test
  void straddlingAWindowBoundaryIsNotReliable() {
    Clock clock = mock(Clock.class);
    when(clock.getZone()).thenReturn(ZoneOffset.UTC);
    when(clock.instant()).thenReturn(NOW.minusMillis(1), NOW.plusMillis(1));
    when(vouchers.queryVoucherBatch(List.of(SHOP)))
        .thenReturn(Result.ok(List.of(timed(1).setBeginTime(AT))));
    var result = new VoucherTools(vouchers, orders, clock).batch("7", List.of(SHOP), null, false);
    assertEquals("unknown", result.byShop().get(SHOP).getFirst().admission());
  }

  @Test
  void failedQueryAndCorruptRowsAreNotReportedAsAnEmptyCatalog() {
    when(vouchers.queryVoucherBatch(List.of(SHOP)))
        .thenThrow(new IllegalStateException("private"))
        .thenReturn(Result.fail("private"))
        .thenReturn(
            Result.ok(
                Arrays.asList(
                    null,
                    free(),
                    b(),
                    b(),
                    a(),
                    timed(9).setStatus(2),
                    timed(10).setPayValue(-1L))));
    for (int i = 0; i < 2; i++) {
      Batch damaged = tools.batch("7", List.of(SHOP), 25000L, false);
      assertTrue(damaged.incomplete());
      assertTrue(damaged.byShop().get(SHOP).isEmpty());
    }
    Batch mixed = tools.batch("7", List.of(SHOP), 25000L, false);
    assertTrue(mixed.incomplete());
    assertEquals(List.of("841001"), mixed.byShop().get(SHOP).stream().map(Offer::id).toList());
    verifyNoInteractions(orders);
  }

  @Test
  void mineRequiresTheCurrentPrincipalBeforeAnyRead() {
    UserHolder.removeUser();
    assertEquals(
        401,
        assertThrows(TurnFailure.class, () -> tools.batch("7", List.of(SHOP), null, true))
            .status());
    login();
    assertEquals(
        401,
        assertThrows(TurnFailure.class, () -> tools.batch("8", List.of(SHOP), null, true))
            .status());
    verifyNoInteractions(vouchers, orders);
  }

  @Test
  void onlyTheSelectedStoreUsesTheWalletAndBill() {
    login();
    wallet(true);
    List<Long> shops = List.of(SHOP, OTHER);
    when(vouchers.queryVoucherBatch(shops)).thenReturn(Result.ok(List.of(a(), b(), free())));
    when(orders.list(any(QueryWrapper.class))).thenReturn(List.of(bought()));
    Batch batch = tools.batch("7", shops, 25000L, SHOP);
    assertFalse(batch.incomplete());
    List<Offer> local = batch.byShop().get(SHOP);
    assertEquals("unconfirmed", local.getFirst().ownership());
    assertEquals(23900L, local.getFirst().spendCents());
    assertEquals("held", local.getLast().ownership());
    assertEquals(16900L, local.getLast().historicalCents());
    assertEquals(5000L, local.getLast().spendCents());
    Offer remote = batch.byShop().get(OTHER).getFirst();
    assertNull(remote.spendCents());
    assertEquals("unchecked", remote.ownership());
    verify(orders).queryMyOrders(1, true);
    verify(orders).list(any(QueryWrapper.class));
    verifyNoMoreInteractions(orders);
  }

  @Test
  void publicScreenUsesTheOriginalAmountEvenWhenTheSelectedStoreHasAPrivateBill() {
    login();
    wallet(true);
    List<Long> shops = List.of(SHOP, OTHER);
    when(vouchers.queryVoucherBatch(shops)).thenReturn(Result.ok(List.of(b(), threshold())));
    when(orders.list(any(QueryWrapper.class)))
        .thenReturn(List.of(bought().setRulesSnapshot("旧规则")));
    Batch batch = tools.batch("7", shops, 25000L, SHOP);
    assertNull(batch.byShop().get(SHOP).getFirst().spendCents());
    assertNull(batch.byShop().get(OTHER).getFirst().spendCents());
    assertTrue(batch.applicable(SHOP, 30000L));
    assertTrue(batch.applicable(OTHER, 30000L));
    assertFalse(batch.applicable(OTHER, 29999L));
    assertFalse(batch.applicable(SHOP, null));
    assertFalse(batch.applicable(SHOP, Long.MAX_VALUE));
    assertFalse(batch.applicable(33L, 30000L));
    verify(vouchers).queryVoucherBatch(shops);
    verify(orders).queryMyOrders(1, true);
    verify(orders).list(any(QueryWrapper.class));
    verifyNoMoreInteractions(orders, vouchers);
  }

  @Test
  void publicScreenDoesNotPromoteUnverifiedOffersOrIgnoreThresholds() {
    for (Voucher bad :
        List.of(
            threshold().setRules("不适用"),
            threshold().setPayValue(5901L),
            threshold().setOrderable(false),
            threshold()
                .setId(841005L)
                .setTitle("过期券")
                .setPayValue(4900L)
                .setRules(RULE + "，有效期至2020-01-01"))) {
      when(vouchers.queryVoucherBatch(List.of(OTHER))).thenReturn(Result.ok(List.of(bad)));
      assertFalse(tools.batch("7", List.of(OTHER), 30000L, false).applicable(OTHER, 30000L));
    }
    login();
    wallet(false);
    when(vouchers.queryVoucherBatch(List.of(OTHER))).thenReturn(Result.ok(List.of(threshold())));
    when(orders.list(any(QueryWrapper.class))).thenReturn(List.of());
    Batch batch = tools.batch("7", List.of(OTHER), 30000L, true);
    assertEquals("yes", batch.byShop().get(OTHER).getFirst().applicability());
    assertFalse(batch.applicable(OTHER, 29999L));
  }

  @Test
  void sameSecondRepurchaseUsesTheLatestOrderEvenForASingleVoucher() {
    login();
    wallet(true);
    when(vouchers.queryVoucherBatch(List.of(SHOP))).thenReturn(Result.ok(List.of(b())));
    var cancelled = bought().setId(900L).setStatus(4).setCreateTime(AT);
    when(orders.list(any(QueryWrapper.class)))
        .thenAnswer(
            invocation -> {
              QueryWrapper<VoucherOrder> wrapper = invocation.getArgument(0);
              assertTrue(
                  wrapper
                      .getSqlSegment()
                      .replace(" ", "")
                      .contains("ORDERBYcreate_timeDESC,idDESC"));
              assertTrue(wrapper.getParamNameValuePairs().containsValue(7L));
              assertTrue(wrapper.getParamNameValuePairs().containsValue(841002L));
              return List.of(bought().setCreateTime(AT), cancelled);
            });
    Offer latest = mine();
    assertEquals("held", latest.ownership());
    assertEquals(5000L, latest.spendCents());
    verify(orders).queryMyOrders(1, true);
    verify(orders).list(any(QueryWrapper.class));
    verifyNoMoreInteractions(orders);
  }

  @Test
  void historicalPriceNeverFallsBackToCurrentPrice() {
    login();
    wallet(true);
    when(vouchers.queryVoucherBatch(List.of(SHOP))).thenReturn(Result.ok(List.of(b())));
    when(orders.list(any(QueryWrapper.class)))
        .thenReturn(List.of(bought().setPayValueSnapshot(null)))
        .thenReturn(List.of(bought().setPayValueSnapshot(10000L)))
        .thenReturn(List.of(bought().setRulesSnapshot("旧规则")));
    Offer legacy = mine();
    assertNull(legacy.historicalCents());
    assertEquals(5000L, legacy.spendCents());
    Offer oldPrice = mine();
    assertEquals(10000L, oldPrice.historicalCents());
    assertEquals(5000L, oldPrice.spendCents());
    Offer conflict = mine();
    assertEquals("held", conflict.ownership());
    assertNull(conflict.spendCents());
  }

  private Offer mine() {
    return tools.batch("7", List.of(SHOP), 25000L, true).byShop().get(SHOP).getFirst();
  }

  @Test
  void latestOrderStateDoesNotImplyPaymentOrARepeatPurchase() {
    login();
    wallet(false);
    when(vouchers.queryVoucherBatch(List.of(SHOP))).thenReturn(Result.ok(List.of(b())));
    Map<Integer, String> states =
        Map.of(1, "unpaid", 3, "used", 4, "cancelled", 5, "refunding", 6, "refunded", 7, "unknown");
    states.forEach(
        (code, expected) -> {
          when(orders.list(any(QueryWrapper.class))).thenReturn(List.of(bought().setStatus(code)));
          Offer offer = mine();
          assertEquals(expected, offer.ownership());
          assertNull(offer.historicalCents());
          if (code == 4) {
            assertEquals(21900L, offer.spendCents());
          } else {
            assertNull(offer.spendCents());
          }
        });
  }

  @Test
  void repositoryFailureForeignOrderOrStaleWalletCannotProduceAQuote() {
    login();
    when(vouchers.queryVoucherBatch(List.of(SHOP))).thenReturn(Result.ok(List.of(b())));
    wallet(true);
    when(orders.list(any(QueryWrapper.class)))
        .thenReturn(List.of(bought().setUserId(8L)))
        .thenReturn(List.of(bought().setShopIdSnapshot(OTHER)))
        .thenReturn(List.of(bought().setVoucherId(841001L)))
        .thenReturn(List.of(bought().setStatus(4)))
        .thenReturn(List.of(bought().setId(902L)))
        .thenThrow(new IllegalStateException());
    for (int i = 0; i < 6; i++) {
      Batch result = tools.batch("7", List.of(SHOP), 25000L, true);
      Offer offer = result.byShop().get(SHOP).getFirst();
      assertTrue(result.incomplete());
      assertEquals("unknown", offer.ownership());
      assertNull(offer.spendCents());
      assertNull(offer.historicalCents());
    }
    when(orders.queryMyOrders(1, true)).thenReturn(Result.fail("不可用"));
    assertNull(mine().spendCents());
  }
}
