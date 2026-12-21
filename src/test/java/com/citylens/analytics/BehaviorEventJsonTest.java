package com.citylens.analytics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class BehaviorEventJsonTest {
  @Test
  void jackson3ReadsOldKafkaAndOutboxMessagesWithoutChangingTheTimestampField() {
    // 直接使用 Jackson 2.11.4 按旧项目 NON_NULL 配置生成的两条样本。若用新版先写再读，
    // 读写两端同时改名也会通过，无法发现升级后尚未消费的 Kafka 消息和 Outbox 记录读不出来。
    String visitJson =
        "{\"schemaVersion\":1,\"eventId\":\"5062e6b0-8ac8-4389-8ee7-4632ff7cc45d\","
            + "\"shopId\":127,\"action\":\"VISIT\",\"occurredAt\":1700000000001}";
    String paidJson =
        "{\"schemaVersion\":1,\"eventId\":\"order:12345\",\"shopId\":127,\"userId\":452,"
            + "\"action\":\"PAID\",\"occurredAt\":1700000000002}";

    // 只复用应用的空值策略，保持 Jackson 3 对原始数值类型的严格检查。构造器选错时，
    // 旧消息没有 occurredAtMillis，反序列化会在业务层调用 validate() 之前失败。
    JsonMapper json =
        JsonMapper.builder()
            .changeDefaultPropertyInclusion(
                inclusion -> inclusion.withValueInclusion(JsonInclude.Include.NON_NULL))
            .build();
    BehaviorEvent visit = json.readValue(visitJson, BehaviorEvent.class);
    BehaviorEvent paid = json.readValue(paidJson, BehaviorEvent.class);
    visit.validate();
    paid.validate();
    assertNull(visit.getUserId());
    assertEquals(1700000000001L, visit.getOccurredAt());
    assertEquals("order:12345", paid.getEventId());
    assertEquals(1700000000002L, paid.getOccurredAt());

    // 对比 JSON 树以忽略字段顺序，同时检查原字段、数值和匿名访问的缺省 userId 都保持兼容。
    JsonNode encodedVisit = json.readTree(json.writeValueAsString(visit));
    assertFalse(encodedVisit.has("occurredAtMillis"));
    assertEquals(json.readTree(visitJson), encodedVisit);
    assertEquals(json.readTree(paidJson), json.readTree(json.writeValueAsString(paid)));
  }

  @Test
  void versionTwoPreservesBusinessIdentityAndIgnoresFutureOptionalFields() {
    // 用固定的上游报文验证兼容扩展。匿名访客标识只用于分析，不能写进登录用户字段。
    String message =
        """
        {"schemaVersion":2,"eventId":"visit:101","shopId":127,"action":"VISIT",
         "occurredAt":1700000000001,"source":"SHOP","objectId":127,
         "visitorId":"0731528789abcdef0731528789abcdef","extra":{"channel":"app"}}
        """;
    JsonMapper json = JsonMapper.builder().build();
    BehaviorEvent visit = json.readValue(message, BehaviorEvent.class);
    visit.validate();
    assertEquals(2, visit.getSchemaVersion());
    assertEquals("SHOP", visit.getSource());
    assertEquals(127L, visit.getObjectId());
    assertEquals("0731528789abcdef0731528789abcdef", visit.getVisitorId());
    assertNull(visit.getUserId());

    // 下单事件的业务对象是订单，店铺编号独立保留。两种订单来源使用相同的序列化协议。
    for (String source : List.of("ORDINARY", "SECKILL")) {
      BehaviorEvent order =
          BehaviorEvent.current("order:88", 127, 452L, "ORDER", 1700000000002L, source, 88, null);
      order.validate();
      String raw = json.writeValueAsString(order);
      JsonNode encoded = json.readTree(raw);
      assertEquals(2, encoded.get("schemaVersion").asInt());
      assertEquals(88L, encoded.get("objectId").asLong());
      assertEquals(127L, encoded.get("shopId").asLong());
      assertEquals(source, encoded.get("source").asString());
      assertEquals(order, json.readValue(raw, BehaviorEvent.class));
    }
  }

  @Test
  void versionTwoRejectsMismatchedVisitsAndOrdersWithoutBuyers() {
    // 合法 JSON 也可能表达错误的业务事实。店铺与访问对象不一致、匿名下单都应在聚合前被拒绝。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            BehaviorEvent.current("visit:1", 127, null, "VISIT", 1700000000001L, "SHOP", 128, null)
                .validate());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            BehaviorEvent.current(
                    "order:2", 127, null, "ORDER", 1700000000002L, "ORDINARY", 2, null)
                .validate());
  }
}
