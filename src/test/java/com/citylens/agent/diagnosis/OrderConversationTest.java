package com.citylens.agent.diagnosis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class OrderConversationTest {
  private static TurnRequest parse(String action) {
    return TurnRequest.parse(
        ("{\"clientTurnId\":\"1720000000000-abcdefghijklmnop\",\"action\":" + action + "}")
            .getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void acceptOnlyOneBoundedSubjectAndNoClientAuthority() {
    assertEquals(
        "9223372036854775807",
        parse("{\"type\":\"diagnose_request\",\"requestId\":\"9223372036854775807\"}").argument());
    assertEquals(
        "7:8",
        parse("{\"type\":\"compare_requests\",\"requestId\":\"7\",\"secondRequestId\":\"8\"}")
            .argument());
    for (String action :
        List.of(
            "{\"type\":\"diagnose_order\",\"orderId\":42}",
            "{\"type\":\"diagnose_order\",\"orderId\":\"01\"}",
            "{\"type\":\"diagnose_voucher\",\"voucherId\":\"-1\"}",
            "{\"type\":\"diagnose_request\",\"requestId\":\"9223372036854775808\"}",
            "{\"type\":\"compare_requests\",\"requestId\":\"7\"}",
            "{\"type\":\"recent_orders\",\"userId\":\"1\"}",
            "{\"type\":\"diagnose_order\",\"orderId\":\"1\",\"status\":\"PAID\"}")) {
      assertEquals(400, assertThrows(TurnFailure.class, () -> parse(action)).status());
    }
  }

  @Test
  void explicitIdWinsAndMixedActionIsNeverReadAsAnOrder() {
    assertEquals("request:4", OrderConversation.question("查一下回执 4", "order:5"));
    assertEquals("order:5", OrderConversation.question("刚才扣款了吗？", "order:5"));
    assertEquals("order:5", OrderConversation.question("这是免费券吗", "5"));
    assertEquals("pair:7:8", OrderConversation.question("回执 7 和 8", ""));
    assertEquals("voucher:9", OrderConversation.question("活动券号9", ""));
    assertEquals("voucher:9", OrderConversation.question("我刚才买过吗", "voucher:9"));
    assertEquals("recent:", OrderConversation.question("我的订单", "order:5"));
    assertEquals("recent:", OrderConversation.question("不记得哪张券", ""));
    assertNull(OrderConversation.question("美食，必须有券", "order:5"));
    assertNull(OrderConversation.question("帮我支付订单 55", ""));
    assertNull(OrderConversation.question("看看店铺分类，顺便查我的订单 4", ""));
    assertNull(OrderConversation.question("凭据 55", ""));
    assertNull(OrderConversation.question("订单号 34 56", ""));
    assertNull(OrderConversation.question("订单号 9223372036854775808", ""));
  }

  @Test
  void followUpKeepsTheSelectedSubject() {
    for (String question :
        List.of(
            "订单列表里找不到，抢到了吗",
            "点两次抢券，拿到了两张吗",
            "到底扣款了吗",
            "免费领的券显示已支付",
            "这次抢券成功了吗",
            "卡住了，要不要重试",
            "之前取消过，后来又领到了吗",
            "怎么状态又变成处理中",
            "刚才网络断了，点过两次",
            "不记得哪张券",
            "这是免费券吗",
            "帮我看这笔受理进度")) {
      assertEquals("recent:", OrderConversation.question(question, ""));
      assertEquals("request:42", OrderConversation.question(question, "request:42"));
    }
  }

  @Test
  void freeTextNeverProvesTwoClicks() {
    assertEquals("request:9", OrderConversation.question("点两次抢券，拿到了两张吗", "request:9"));
    assertEquals("choose:", OrderConversation.question("扣钱了吗", "choose:"));
    assertNull(OrderConversation.question("我买过吗", "voucher:42"));
  }
}
