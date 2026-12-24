package com.citylens.agent.checkout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.agent.checkout.CheckoutMapper.Saved;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.entity.Voucher;
import com.citylens.service.IAgentCheckoutService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class CheckoutTest {
  private final String id = "a".repeat(32);
  private final String key = "b".repeat(32);
  private final String proof = "c".repeat(32);
  private final JsonMapper json = JsonMapper.builder().build();

  @Test
  void confirmationHasItsOwnStrictBodyAndRedactedRepresentations() {
    var input = Map.of("draftId", id, "idempotencyKey", key, "proof", proof);
    String text = json.writeValueAsString(input);
    var keys = CheckoutInput.keys(text.getBytes(StandardCharsets.UTF_8), true);
    assertEquals(proof, keys.proof());
    assertFalse(keys.toString().contains(id));
    assertFalse(
        new IAgentCheckoutService.Draft(id, key, proof, "1", "店", "2", "券", "规则", 0, 10, 1)
            .toString()
            .contains(proof));
    assertThrows(TurnFailure.class, () -> CheckoutInput.keys(json.writeValueAsBytes(input), false));
    for (String invalid :
        new String[] {
          text + text,
          text.replaceFirst("\\{", "{\"draftId\":\"x\","),
          text.replace(proof, "确认"),
          "{\"message\":\"确认\"}",
          text + " ".repeat(1024)
        }) {
      assertEquals(
          400,
          assertThrows(
                  TurnFailure.class,
                  () -> CheckoutInput.keys(invalid.getBytes(StandardCharsets.UTF_8), true))
              .status());
    }
  }

  @Test
  void quoteRejectsClientPriceOwnerAndCoercedVersion() {
    var input =
        new java.util.HashMap<String, Object>(
            Map.of(
                "clientTurnId",
                "1799999999999-" + key,
                "sessionId",
                key,
                "version",
                2,
                "listVersion",
                id,
                "voucherId",
                "841003",
                "shopId",
                "840002"));
    assertEquals(841003, CheckoutInput.selection(json.writeValueAsBytes(input)).voucherId());
    for (String extra : new String[] {"payCents", "userId", "intent", "orderId"}) {
      input.put(extra, 1);
      assertThrows(TurnFailure.class, () -> CheckoutInput.selection(json.writeValueAsBytes(input)));
      input.remove(extra);
    }
    input.put("version", "2");
    assertThrows(TurnFailure.class, () -> CheckoutInput.selection(json.writeValueAsBytes(input)));
  }

  @Test
  void mockAndExplicitUsersAreBothRequired() {
    for (var gate :
        new CheckoutPolicy[] {
          new CheckoutPolicy("1", "paid", false, false, false),
          new CheckoutPolicy("1", "paid", true, true, false),
          new CheckoutPolicy("1", "paid", true, false, true),
          new CheckoutPolicy("*", "paid", true, false, false),
          new CheckoutPolicy("2", "paid", true, false, false)
        }) {
      assertFalse(gate.visible("1", 0));
      assertEquals(403, assertThrows(TurnFailure.class, () -> gate.access("1", "result")).status());
    }
  }

  @Test
  void switchesAndResultsHaveSeparateAdmission() {
    var off = new CheckoutPolicy("1", "off", true, false, false);
    assertThrows(TurnFailure.class, () -> off.access("1", "confirm"));
    off.access("1", "result");
    var draft = new CheckoutPolicy("1", "draft", true, false, false);
    assertTrue(draft.visible("1", 100));
    assertFalse(draft.writable(0));
    var free = new CheckoutPolicy("1,2", "free", true, false, false);
    assertTrue(free.visible("2", 0));
    assertFalse(free.visible("2", 100));
    for (int i = 0; i < 30; i++) {
      free.access("1", "confirm");
    }
    assertEquals(429, assertThrows(TurnFailure.class, () -> free.access("1", "confirm")).status());
    free.access("1", "result");
    free.access("2", "confirm");
    assertTrue(new CheckoutPolicy("1", "paid", true, false, false).writable(8900));
  }

  @Test
  void firstPurchaseMatchesTheEntireLockedVoucherAndExpiry() {
    long now = Instant.parse("2026-12-24T00:00:00Z").toEpochMilli();
    String rule = "V1：全时段全单抵扣，单张使用，不叠加，可补差，无附加费";
    var saved =
        new Saved(
            id, 1, "login", "key", "proof", "boot", "turn", "session", 1, "list", 840001, "店",
            841001, "A券", rule, "1", 8900, 10000, 0, now + 1, null);
    var voucher = new Voucher();
    voucher.setId(841001L);
    voucher.setShopId(840001L);
    voucher.setStatus(1);
    voucher.setType(0);
    voucher.setTitle("A券");
    voucher.setRules(rule);
    voucher.setPayValue(8900L);
    voucher.setActualValue(10000L);
    assertTrue(CheckoutService.valid(saved, voucher, Instant.ofEpochMilli(now)));
    assertFalse(CheckoutService.valid(saved, voucher, Instant.ofEpochMilli(now + 1)));
    voucher.setPayValue(9000L);
    assertFalse(CheckoutService.valid(saved, voucher, Instant.ofEpochMilli(now)));
    voucher.setPayValue(8900L);
    voucher.setType(1);
    assertFalse(CheckoutService.valid(saved, voucher, Instant.ofEpochMilli(now)));
    voucher.setType(0);
    voucher.setRules(rule + "改");
    assertFalse(CheckoutService.valid(saved, voucher, Instant.ofEpochMilli(now)));
    assertNotEquals(saved.selection().toString(), id);
  }
}
