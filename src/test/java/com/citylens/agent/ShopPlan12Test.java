package com.citylens.agent;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.security.DiscoveryQuestion;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ShopPlan12Test {
  private static ShopPlan decode(String fields, String clear) {
    String reply =
        """
        {"requestId":"id","intent":"find_shops","set":{%s},"clear":[%s]}
        """;
    return ShopPlan.decode(reply.formatted(fields, clear).getBytes(UTF_8), "id");
  }

  @Test
  void onlyCompletePublicSceneQuestionsCanLeaveJava() {
    for (String text :
        List.of(
            "今晚九点还能吃饭，最好安静",
            "明天下午两点半在咖啡店办公",
            "可以看书，有插座吗",
            "不要求插座",
            "不要求 Wi-Fi",
            "取消无线网要求",
            "取消设施要求",
            "晚九点安静聊天",
            "今晚九点，想找一家安静的店聊天",
            "多人聚餐，必须有包厢",
            "1 公里内的美食，人均 50 元以内，必须有包厢，全部锁定",
            "距离必须在1公里内，人均必须不超过50元",
            "锁定预算，解锁距离",
            "取消场景，不限时间")) {
      assertTrue(DiscoveryQuestion.accepts(text), text);
    }
    for (String text :
        List.of(
            "九点查订单",
            "咖啡店办公，查询我的券包",
            "有插座吗，支付",
            "多人聚餐，30.25,120.1",
            "咖啡店办公18800000000",
            "21:00，地址",
            "9点抢券",
            "今晚吃饭 token=abc",
            "只提高人均")) {
      assertFalse(DiscoveryQuestion.accepts(text), text);
    }
  }

  @Test
  void scenesDoNotOverrideExplicitFiltersAndOnlyRequestedFieldsAreCleared() {
    var start =
        decode(
                "\"category\":\"咖啡\",\"maxPrice\":50,\"radiusMeters\":1000,"
                    + "\"preferences\":[{\"feature\":\"privateRoom\",\"strength\":\"required\"}]",
                "")
            .apply(ShopPlan.Filters.empty());
    var planned =
        decode(
                "\"scene\":\"work\",\"visitTime\":\"21:30\",\"visitDay\":\"tomorrow\","
                    + "\"facility\":\"socket\",\"facilityRequired\":true,"
                    + "\"lockPrice\":true,\"lockRadius\":true",
                "")
            .apply(start);
    assertEquals("咖啡", planned.text("category"));
    assertEquals("work", planned.text("scene"));
    assertEquals("21:30", planned.text("visitTime"));
    assertEquals("tomorrow", planned.text("visitDay"));
    assertTrue(planned.on("facilityRequired"));
    assertTrue(planned.on("lockPrice"));
    assertTrue(planned.on("lockRadius"));
    assertEquals(Map.of("privateRoom", "required"), planned.values().get("preferences"));
    var reset =
        decode("", "\"scene\",\"visitDay\",\"visitTime\",\"facility\",\"maxPrice\",\"lockRadius\"")
            .apply(planned);
    assertEquals(
        Map.of(
            "category",
            "咖啡",
            "radiusMeters",
            1000,
            "preferences",
            Map.of("privateRoom", "required")),
        reset.values());
    assertEquals(50, planned.number("maxPrice"));
  }

  @Test
  void hardFacilitiesCannotBeRemovedByAnOverbroadOrMismatchedPlan() {
    var hard =
        decode("\"facility\":\"both\",\"facilityRequired\":true", "")
            .apply(ShopPlan.Filters.empty());
    var all = decode("", "\"facility\"");
    var socket = decode("", "\"facility.socket\"");
    var wifi = decode("", "\"facility.wifi\"");
    assertTrue(all.allowsFacilityChange(hard, "取消设施要求"));
    assertFalse(all.allowsFacilityChange(hard, "不要求插座"));
    assertFalse(all.allowsFacilityChange(hard, "不要求 Wi-Fi"));
    assertTrue(socket.allowsFacilityChange(hard, "不需要插座了"));
    assertFalse(socket.allowsFacilityChange(hard, "不要求无线网"));
    assertTrue(wifi.allowsFacilityChange(hard, "不要求 Wi-Fi"));
    assertFalse(wifi.allowsFacilityChange(hard, "不要求插座"));
    assertFalse(
        decode("\"facility\":\"both\",\"facilityRequired\":false", "")
            .allowsFacilityChange(hard, "有插座和无线网吗"));
  }

  @Test
  void removingOneFacilityKeepsAnyOtherRequirement() {
    for (String target : List.of("socket", "wifi")) {
      String remaining = target.equals("socket") ? "wifi" : "socket";
      var remove = decode("", "\"facility." + target + "\"");
      var removeOther = decode("", "\"facility." + remaining + "\"");
      for (boolean hard : List.of(true, false)) {
        var both =
            decode(
                    "\"category\":\"咖啡\",\"facility\":\"both\""
                        + (hard ? ",\"facilityRequired\":true" : ""),
                    "")
                .apply(ShopPlan.Filters.empty());
        var one = remove.apply(both);
        assertEquals(remaining, one.text("facility"));
        assertEquals(hard, one.on("facilityRequired"));
        assertEquals(one, remove.apply(one));
        var none = removeOther.apply(one);
        assertEquals(Map.of("category", "咖啡"), none.values());
        assertEquals(none, decode("", "\"facility.socket\",\"facility.wifi\"").apply(both));
        assertEquals(none, decode("", "\"facility\"").apply(both));
      }
      assertThrows(
          IllegalArgumentException.class,
          () -> decode("\"facility\":\"both\"", "\"facility." + target + "\""));
    }
    assertThrows(IllegalArgumentException.class, () -> decode("", "\"facility.both\""));
  }

  @Test
  void rejectsInventedTimePermissionAndCoercedFlags() {
    for (String field :
        List.of(
            "\"visitTime\":\"24:00\"",
            "\"visitTime\":\"21:60\"",
            "\"visitTime\":\"9:00\"",
            "\"visitTime\":2100",
            "\"visitDay\":\"2026-12-24\"",
            "\"scene\":\"order\"",
            "\"facility\":\"reserved\"",
            "\"facilityRequired\":true",
            "\"lockPrice\":1",
            "\"lockRadius\":\"true\"",
            "\"visitDay\":\"today\",\"visitDay\":\"tomorrow\"",
            "\"location\":true")) {
      assertThrows(IllegalArgumentException.class, () -> decode(field, ""));
    }
    assertThrows(
        IllegalArgumentException.class, () -> decode("\"lockRadius\":true", "\"radiusMeters\""));
    assertThrows(IllegalArgumentException.class, () -> decode("\"scene\":\"work\"", "\"scene\""));
  }
}
