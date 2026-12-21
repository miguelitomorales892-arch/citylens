package com.citylens.experience;

import static com.citylens.utils.RedisConstants.LOGIN_USER_KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.citylens.entity.Voucher;
import com.citylens.mapper.MessageMapper;
import com.citylens.mapper.VoucherMapper;
import java.sql.Connection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.client.RestTestClient;
import tools.jackson.databind.JsonNode;

// Boot 4 将 HTTP 测试客户端独立成模块，随机端口测试通过下方注解显式启用 RestTestClient。
// 保留真实 HTTP 访问，让匿名、本人、其他账号三种请求都经过登录与归属校验。
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citylens.experience.enabled=true", "citylens.analytics.enabled=true",
      "citylens.analytics.group=citylens-experience-integration", "citylens.mq.enabled=false",
      "citylens.reliability.scheduling-enabled=false"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExperienceIntegrationTest {
  @Autowired private RestTestClient http;
  // DataSource 属于 Java SE 的 JDBC 接口，迁移 Servlet 到 Jakarta 时仍保留 javax.sql。
  @Autowired private DataSource dataSource;
  @Autowired private StringRedisTemplate redis;
  @Autowired private VoucherMapper vouchers;
  @Autowired private MessageMapper messages;

  @BeforeEach
  void guardIsolation() throws Exception {
    try (Connection connection = dataSource.getConnection()) {
      assertEquals("citylens_optimization_test", connection.getCatalog());
    }
    redis.delete("limit:experience-ip:127.0.0.1");
  }

  @Test
  void anonymousCacheReportsActualScopeHitsWhileOrdersAndAdministrationStayProtected()
      throws Exception {
    JsonNode caps = jsonBody(http.get().uri("/experience/capabilities"));
    assertTrue(caps.path("data").path("enabled").asBoolean());
    assertFalse(caps.toString().contains("monitorToken"));
    JsonNode result = jsonBody(http.get().uri("/experience/cache?shopId=1"));
    assertTrue(result.path("success").asBoolean());
    JsonNode reads = result.path("data").path("reads");
    assertEquals(2, reads.size());
    assertEquals("scope", reads.get(1).path("events").get(0).path("layer").asString());
    assertEquals("hit", reads.get(1).path("events").get(0).path("result").asString());
    // 保护接口可能没有 JSON 正文，直接断言 401，避免把解析失败误当作正确的拒绝访问。
    http.get().uri("/experience/orders/1").exchange().expectStatus().isUnauthorized();
    http.get().uri("/ops/messages/failures").exchange().expectStatus().isUnauthorized();
  }

  @Test
  void submittedVisitIdsBecomePersistedThroughRealKafka() throws Exception {
    JsonNode submitted = jsonBody(http.post().uri("/experience/visits?shopId=1"));
    assertTrue(submitted.path("success").asBoolean());
    JsonNode ids = submitted.path("data").path("eventIds");
    assertEquals(3, ids.size());
    String query =
        String.join(",", ids.get(0).asString(), ids.get(1).asString(), ids.get(2).asString());
    long deadline = System.currentTimeMillis() + 30000;
    while (System.currentTimeMillis() < deadline) {
      JsonNode response = jsonBody(http.get().uri("/experience/visits?eventIds=" + query));
      assertTrue(response.path("success").asBoolean());
      JsonNode receipts = response.path("data");
      boolean complete = receipts.size() == 3;
      for (int i = 0; i < receipts.size(); i++) {
        JsonNode receipt = receipts.get(i);
        assertEquals(ids.get(i).asString(), receipt.path("eventId").asString());
        assertFalse(receipt.has("user_id"));
        complete &=
            "PERSISTED".equals(receipt.path("state").asString())
                && receipt.path("shopId").asLong() == 1;
      }
      if (complete) {
        return;
      }
      Thread.sleep(1000);
    }
    fail("本次三个浏览事件未在 30 秒内通过真实 Kafka 落库");
  }

  @Test
  void ownerSeesRealOutboxEventsAndAnotherAccountCannotReadThem() throws Exception {
    Voucher fixture =
        new Voucher()
            .setShopId(1L)
            .setTitle("experience-test")
            .setRules("test")
            .setPayValue(100L)
            .setActualValue(200L)
            .setType(0)
            .setStatus(1);
    vouchers.insert(fixture);
    long sku = fixture.getId();
    String owner = session(918102L);
    String other = session(918103L);
    try {
      // 每次单独绑定登录头，防止订单归属测试把上一次请求的身份带入下一次请求。
      JsonNode created =
          jsonBody(
              http.post().uri("/voucher-order/ordinary/" + sku).header("Authorization", owner));
      assertTrue(created.path("success").asBoolean(), created.toString());
      // 继续按 long 读取真实订单号，避免经浮点数中转而在查询时丢失末位精度。
      long orderId = created.path("data").asLong();
      String path = "/experience/orders/" + orderId;
      JsonNode progress = jsonBody(http.get().uri(path).header("Authorization", owner));
      assertTrue(progress.path("success").asBoolean());
      assertTrue(progress.path("data").size() > 0);
      assertFalse(progress.toString().contains("payload"));
      boolean createdEvent = false;
      for (JsonNode row : progress.path("data")) {
        createdEvent |= "ORDER_CREATED".equals(row.path("kind").asString());
      }
      assertTrue(createdEvent);
      JsonNode denied = jsonBody(http.get().uri(path).header("Authorization", other));
      assertFalse(denied.path("success").asBoolean());
      assertTrue(messages.selectOrderProgress(orderId, 918103L).isEmpty());
    } finally {
      redis.delete(LOGIN_USER_KEY + owner);
      redis.delete(LOGIN_USER_KEY + other);
    }
  }

  private String session(long userId) {
    String token = UUID.randomUUID().toString();
    Map<String, String> user = new HashMap<>();
    user.put("id", String.valueOf(userId));
    user.put("nickName", "isolated-test");
    redis.opsForHash().putAll(LOGIN_USER_KEY + token, user);
    redis.expire(LOGIN_USER_KEY + token, 5, TimeUnit.MINUTES);
    return token;
  }

  // Boot 4 默认使用 Jackson 3。客户端通过消息转换器直接解码为 tools.jackson 的 JsonNode，
  // 替代旧版取字符串后手工 readTree 的步骤。文本字段统一用 asString，保留逐条回执匹配。
  private JsonNode jsonBody(RestTestClient.RequestHeadersSpec<?> request) {
    return request.exchange().expectStatus().isOk().returnResult(JsonNode.class).getResponseBody();
  }
}
