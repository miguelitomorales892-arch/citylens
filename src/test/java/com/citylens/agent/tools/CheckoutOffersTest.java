package com.citylens.agent.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citylens.agent.checkout.CheckoutPolicy;
import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Voucher;
import com.citylens.service.IVoucherOrderService;
import com.citylens.service.IVoucherService;
import com.citylens.utils.UserHolder;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

class CheckoutOffersTest {
  @AfterEach
  void clear() {
    UserHolder.removeUser();
  }

  @ParameterizedTest
  @CsvSource({
    "1,1,双人火锅抵用券,80 元抵 100 元,8000,10000,堂食使用，每桌限用一张。",
    "2,1,小食立减券,免费领 10 元券,0,1000,堂食购买任意锅底可抵扣一份小食，最高抵扣 10 元。",
    "3,2,午后茶点券,16 元抵 25 元,1600,2500,下午两点至五点可用，限茶点组合。",
    "4,10,欢唱两小时,工作日下午场,5900,8900,限小包间，请提前预约。",
    "5,17,咖啡尝鲜券,任意咖啡减 5 元,0,500,每杯限用一张，手冲系列除外。",
    "6,18,面包分享券,30 元抵 40 元,3000,4000,仅限当日现烤面包，不能与店内其他优惠同时使用。"
  })
  void dailyTermsAllowOnlyPurchaseAndNeverAuthorizeABillDiscount(
      long id, long shop, String title, String subTitle, long pay, long face, String rules) {
    var user = new UserDTO();
    user.setId(90L);
    UserHolder.saveUser(user);
    var vouchers = mock(IVoucherService.class);
    var orders = mock(IVoucherOrderService.class);
    var policy = new CheckoutPolicy("", "paid", true, false, false, true);
    var tools = new VoucherTools(vouchers, orders, policy);
    var voucher =
        new Voucher()
            .setId(id)
            .setShopId(shop)
            .setTitle(title)
            .setSubTitle(subTitle)
            .setPayValue(pay)
            .setActualValue(face)
            .setRules(rules)
            .setType(0)
            .setStatus(1)
            .setOrderable(true);
    when(vouchers.queryVoucherBatch(List.of(shop))).thenReturn(Result.ok(List.of(voucher)));
    var batch = tools.batch("90", List.of(shop), 20000L, false);
    assertFalse(batch.incomplete());
    var offer = batch.byShop().get(shop).getFirst();
    assertTrue(offer.checkoutEnabled());
    assertEquals("daily-1", offer.checkoutVersion());
    assertEquals(subTitle, offer.subTitle());
    assertEquals("unknown", offer.applicability());
    assertNull(offer.rulesVersion());
    assertNull(offer.spendCents());
    assertNull(offer.savingCents());
    assertFalse(batch.applicable(shop, 20000L));
    var comparison = batch.publicQuotes(shop, 20000L).getFirst();
    assertNull(comparison.checkoutEnabled());
    assertNull(comparison.spendCents());
    assertEquals("unknown", comparison.applicability());
    var json = JsonMapper.builder().build();
    String wire = json.writeValueAsString(offer);
    assertTrue(wire.contains("subTitle"));
    assertFalse(wire.contains("checkoutVersion"));
    assertFalse(wire.contains("rulesVersion"));
    assertNull(VoucherRules.checkoutVersion(voucher, Instant.now(), false));
    assertNull(tools.batch("91", List.of(shop), null, false).byShop().get(shop).getFirst()
        .checkoutEnabled());
    for (var change :
        List.<Consumer<Voucher>>of(
            v -> v.setId(id + 1),
            v -> v.setShopId(shop + 1),
            v -> v.setTitle(title + "改"),
            v -> v.setSubTitle(null),
            v -> v.setPayValue(pay + 1),
            v -> v.setActualValue(face + 1),
            v -> v.setRules(rules + "改"),
            v -> v.setStatus(2),
            v -> v.setType(1))) {
      var modified = json.readValue(json.writeValueAsBytes(voucher), Voucher.class);
      change.accept(modified);
      assertNull(VoucherRules.checkoutVersion(modified, Instant.now(), true));
    }
    verifyNoInteractions(orders);
  }
}
