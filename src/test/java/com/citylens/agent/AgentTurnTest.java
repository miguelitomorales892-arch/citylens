package com.citylens.agent;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.citylens.agent.client.CategoryPlanner;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.security.PublicQuestion;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentTurnTest {
  private static final String ID = "1700000000000-0123456789abcdef";

  private static TurnRequest parse(String fields) {
    return TurnRequest.parse(("{\"clientTurnId\":\"" + ID + "\"," + fields + "}").getBytes(UTF_8));
  }

  @Test
  void rejectsUnsafeOrAmbiguousCommands() {
    for (String fields :
        List.of(
            "\"message\":\" \"",
            "\"message\":\"x\",\"message\":\"y\"",
            "\"message\":\"q\",\"userId\":\"1\"",
            "\"message\":\"q\",\"expectedVersion\":1",
            "\"message\":\"q\",\"location\":{}",
            "\"message\":\"q\",\"action\":{\"type\":\"grant\",\"scope\":\"profile\"}",
            "\"action\":{\"type\":\"select_order\",\"orderId\":12}",
            "\"action\":{\"type\":\"select_order\",\"orderId\":\"9223372036854775808\"}",
            "\"action\":{\"type\":\"grant\",\"scope\":\"order\"}",
            "\"action\":{\"type\":\"clear\"}",
            "\"action\":{\"type\":\"revoke\",\"scope\":\"profile\",\"orderId\":\"1\"}",
            "\"action\":{\"type\":\"payment\"}",
            "\"message\":\"q\"} {\"more\":true",
            "\"message\":\"" + "文".repeat(1001) + "\"")) {
      assertThrows(TurnFailure.class, () -> parse(fields));
    }
  }

  @Test
  void commandsUseDistinctAllowLists() {
    assertEquals("message", parse("\"message\":\"分类\"").operation());
    assertEquals(
        "profile", parse("\"action\":{\"type\":\"grant\",\"scope\":\"profile\"}").argument());
    assertEquals(
        "revoke", parse("\"action\":{\"type\":\"revoke\",\"scope\":\"location\"}").operation());
    assertEquals("2", parse("\"action\":{\"type\":\"select_order\",\"orderId\":\"2\"}").argument());
    assertEquals(1000, parse("\"message\":\"" + "字".repeat(1000) + "\"").message().length());
  }

  @Test
  void onlyPublicCategoriesMayLeaveJava() {
    for (String text : List.of("看看有哪些店铺分类", "分类", "请问有哪些门店类型？", "商家分类有哪些")) {
      assertEquals("public", PublicQuestion.route(text));
    }
    for (String text :
        List.of(
            "看看有哪些店铺分类，我的订单",
            "分类 121.01,31.92",
            "分类 test@example.com",
            "看看有哪些店铺分类231",
            "我想看笔记",
            "我的付款成功了吗",
            "分类\n支付记录",
            "不限价格")) {
      assertEquals("clarify", PublicQuestion.route(text));
    }
    assertEquals("refused", PublicQuestion.route("帮我支付这张券"));
    assertEquals("refused", PublicQuestion.route("代我抢券"));
  }

  @Test
  void plannerRejectsNewActionsDuplicateKeysOrUncorrelatedResponses() {
    String valid = "{\"requestId\":\"x\",\"intent\":\"list_categories\",\"set\":{},\"clear\":[]}";
    assertEquals("categories", CategoryPlanner.validate(valid.getBytes(UTF_8), "x"));
    for (String invalid :
        List.of(
            valid.replace("\"x\"", "\"y\""),
            valid.replace("list_categories", "find_shops"),
            valid.replace("{}", "{\"orderId\":3}"),
            valid.replace("[]", "null"),
            valid.replace("[]", "[\"area\"]"),
            valid.replace("\"x\"", "\"x\",\"requestId\":\"x\""),
            valid.replace("\"x\"", "\"x\",\"url\":\"a\""),
            valid + "{}",
            "null")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> CategoryPlanner.validate(invalid.getBytes(UTF_8), "x"));
    }
  }
}
