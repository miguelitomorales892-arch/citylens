package com.citylens.agent;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.security.DiscoveryQuestion;
import java.util.List;
import org.junit.jupiter.api.Test;

class ShopConversationTest {
  private ShopPlan decode(String set, String clear) {
    return ShopPlan.decode(
        ("{\"requestId\":\"r\",\"intent\":\"find_shops\",\"set\":"
                + set
                + ",\"clear\":"
                + clear
                + "}")
            .getBytes(UTF_8),
        "r");
  }

  @Test
  void rejectsUnknownOrContradictoryDeltas() {
    for (String bad :
        List.of(
            "\"minScore\":51",
            "\"maxPrice\":\"100\"",
            "\"radiusMeters\":5001",
            "\"sort\":\"id desc\"",
            "\"orderId\":1",
            "\"x\":120",
            "\"category\":\"未知\"",
            "\"minScore\":44,\"minScore\":45",
            "\"area\":\"未知\"",
            "\"personalize\":1",
            "\"preferences\":[{\"feature\":\"quiet\",\"strength\":\"x\"}]")) {
      assertThrows(IllegalArgumentException.class, () -> decode("{" + bad + "}", "[]"));
    }
    assertThrows(
        IllegalArgumentException.class, () -> decode("{\"maxPrice\":100}", "[\"maxPrice\"]"));
    assertThrows(IllegalArgumentException.class, () -> decode("{}", "[\"maxPrice\",\"maxPrice\"]"));
    assertThrows(IllegalArgumentException.class, () -> decode("{}", "[\"profile\"]"));
  }

  @Test
  void changesOnePreferenceOrBudgetAtATime() {
    var initial =
        decode(
                "{\"category\":\"美食\",\"keyword\":\"火锅\",\"maxPrice\":100,"
                    + "\"minScore\":45,\"preferences\":"
                    + "[{\"feature\":\"quiet\",\"strength\":\"prefer\"},"
                    + "{\"feature\":\"privateRoom\",\"strength\":\"required\"}]}",
                "[]")
            .apply(ShopPlan.Filters.empty());
    var changed = decode("{\"maxPrice\":120}", "[\"preferences.quiet\"]").apply(initial);
    var last = decode("{}", "[\"maxPrice\"]").apply(changed);
    assertEquals(100, initial.values().get("maxPrice"));
    assertEquals(120, changed.values().get("maxPrice"));
    assertFalse(last.values().containsKey("maxPrice"));
    assertEquals(45, last.values().get("minScore"));
    assertEquals(java.util.Map.of("privateRoom", "required"), last.values().get("preferences"));
    assertEquals("火锅", last.values().get("keyword"));
  }

  @Test
  void acceptsCoordinatesOnlyWithSessionAndMessage() {
    String prefix = "{\"clientTurnId\":\"1700000000000-0123456789abcdef\",\"message\":\"找美食\"";
    String session = ",\"sessionId\":\"" + "a".repeat(32) + "\",\"expectedVersion\":1";
    String point = ",\"location\":{\"x\":120.1,\"y\":30.2}}";
    var ok = TurnRequest.parse((prefix + session + point).getBytes(UTF_8));
    assertEquals(120.1, ok.location().x());
    assertFalse(ok.toString().contains("120"));
    for (String value :
        List.of(
            prefix + point,
            prefix + session + point.replace("120.1", "181"),
            prefix + session + point.replace("30.2", "-91"),
            prefix + session + point.replace("30.2", "true"),
            prefix + session + point.replace("\"y\"", "\"lng\""))) {
      assertThrows(TurnFailure.class, () -> TurnRequest.parse(value.getBytes(UTF_8)));
    }
  }

  @Test
  void releaseJourneyOnlyAcceptsTheTwoPublicChanges() {
    assertTrue(DiscoveryQuestion.accepts("附近 5 公里，评分 4.5 以上，人均 100 的火锅店，必须有券，最好晚餐安静"));
    assertTrue(DiscoveryQuestion.accepts("把预算改成 120"));
    assertTrue(DiscoveryQuestion.accepts("再把预算改成 120"));
    for (String text : List.of("第二家有依据吗", "两个人总共 250 怎么买券", "我刚才买过吗", "把预算改成120，查询订单")) {
      assertFalse(DiscoveryQuestion.accepts(text), text);
    }
  }

  @Test
  void privateAndMixedInputsDoNotReachPlanner() {
    assertTrue(DiscoveryQuestion.accepts("附近500米美食，评分至少4.5，人均100以内"));
    for (String msg :
        List.of(
            "火锅 120.15,30.2",
            "找美食查订单",
            "推荐美食手机号18800000000",
            "美食 token=xyz",
            "找美食，下单",
            "推荐我家地址",
            "找美食，身份证",
            "支付",
            "查我的画像",
            "火锅<script>")) {
      assertFalse(DiscoveryQuestion.accepts(msg), msg);
    }
  }
}
