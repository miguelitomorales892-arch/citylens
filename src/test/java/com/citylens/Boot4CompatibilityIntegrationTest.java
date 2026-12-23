package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.client.RestTestClient;
import tools.jackson.databind.JsonNode;

/** 通过真实端口、MySQL 和 Redis 验证升级后容易出现“编译成功、运行配置却失效”的三个位置。 */
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "citylens.reliability.scheduling-enabled=false")
class Boot4CompatibilityIntegrationTest {
  @Autowired private RestTestClient http;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private RedissonClient redisson;

  @Test
  void onlyAValidSessionIsRenewedAndLogoutDoesNotRecreateIt() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    String token = UUID.randomUUID().toString();
    String key = com.citylens.utils.RedisConstants.LOGIN_USER_KEY + token;
    var ttl = Duration.ofMinutes(com.citylens.utils.RedisConstants.LOGIN_USER_TTL);
    try {
      for (String invalid : new String[] {"0", "-1", "abc", "9223372036854775808"}) {
        redis.opsForHash().put(key, "id", invalid);
        redis.expire(key, Duration.ofSeconds(30));
        http.get()
            .uri("/user/me")
            .header("authorization", token)
            .exchange()
            .expectStatus()
            .isUnauthorized();
        assertTrue(redis.getExpire(key) <= 30 && redis.getExpire(key) > 0);
      }
      redis.opsForHash().putAll(key, Map.of("id", "9007199254740993", "nickName", "测试用户"));
      JsonNode result =
          http.get()
              .uri("/user/me")
              .header("authorization", token)
              .exchange()
              .expectStatus()
              .isOk()
              .returnResult(JsonNode.class)
              .getResponseBody();
      assertNotNull(result);
      assertEquals(9007199254740993L, result.path("data").path("id").asLong());
      assertEquals("测试用户", result.path("data").path("nickName").asString());
      long remaining = redis.getExpire(key);
      assertTrue(remaining <= ttl.toSeconds() && remaining >= ttl.toSeconds() - 5);
      redis.delete(key);
      http.get()
          .uri("/user/me")
          .header("authorization", token)
          .exchange()
          .expectStatus()
          .isUnauthorized();
      assertFalse(redis.hasKey(key));
    } finally {
      redis.delete(key);
    }
  }

  @Test
  void commentWritesRequireLoginAndShareQuotaWithoutBlockingReads() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    // 令牌和限流键均用独立编号。故意发送空正文，以真实 HTTP 检查限流而不向笔记写入测试数据。
    String token = UUID.randomUUID().toString();
    String user =
        Long.toString(
            java.util.concurrent.ThreadLocalRandom.current().nextLong(7000000000L, 9000000000L));
    String key = com.citylens.utils.RedisConstants.LOGIN_USER_KEY + token;
    String url = "/blog-comments";
    http.get().uri(url + "?blogId=1").exchange().expectStatus().isUnauthorized();
    redis.opsForHash().put(key, "id", user);
    try {
      for (int i = 0; i <= 10; i++) {
        http.post()
            .uri(url)
            .header("authorization", token)
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .body("{\"blogId\":1,\"answerId\":0,\"content\":\"\"}")
            .exchange()
            .expectStatus()
            .isEqualTo(i < 10 ? 200 : 429);
      }
      http.get()
          .uri(url + "?blogId=1")
          .header("authorization", token)
          .exchange()
          .expectStatus()
          .isOk();
    } finally {
      redis.delete(key);
      redis.delete("limit:comment-user:" + user);
    }
  }

  @Test
  void publicRecommendationsDoNotSharePersonalizedResponses() {
    // 匿名可用，定位必须成对传入，个性化响应不能被代理持久缓存。
    http.get()
        .uri("/shop/recommendations?limit=2")
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .valueEquals("Cache-Control", "private, no-store")
        .expectBody()
        .jsonPath("$.success")
        .isEqualTo(true);
    http.get()
        .uri("/shop/recommendations?x=121")
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .jsonPath("$.success")
        .isEqualTo(false);
  }

  @Test
  void flywayAppliesTheExistingSchemaThroughV10() {
    // Boot 4 将 Flyway 拆成独立模块。只看应用能启动无法证明历史迁移已执行，
    // 同时检查成功记录和关注关系依赖的毫秒列，防止只导入了基础表。
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    assertEquals(
        10,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM flyway_schema_history WHERE success=1"
                + " AND CAST(version AS UNSIGNED) BETWEEN 1 AND 10 AND type='SQL'",
            Integer.class));
    assertEquals(
        3,
        jdbc.queryForObject(
            "SELECT DATETIME_PRECISION FROM information_schema.columns"
                + " WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='tb_follow_edge'"
                + " AND COLUMN_NAME='created_at'",
            Integer.class));
  }

  @Test
  void bothRedisClientsUseTheSameDatabase() {
    // Spring 管理的 Lettuce 和手动配置的 Redisson 必须看到同一个键。
    // 只用随机临时键，设置过期并主动清理，避免碰到订单、锁或登录会话。
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    String key = "boot4:probe:" + UUID.randomUUID();
    redis.opsForValue().set(key, "visible", Duration.ofSeconds(30));
    try {
      assertEquals(1L, redisson.getKeys().countExists(key));
    } finally {
      redis.delete(key);
    }
  }

  @Test
  void catalogStillPaginatesAndOmitsNullErrorDetails() {
    // 请求一条记录，同时核对数据库总数。若遗漏分页解析器，会一次返回整张表。
    // 通过实际 MVC 编解码验证 Jackson 3 保留原响应字段并省略值为 null 的 errorMsg。
    int total = jdbc.queryForObject("SELECT COUNT(*) FROM tb_shop", Integer.class);
    assertTrue(total > 1);
    JsonNode result =
        http.get()
            .uri("/shop/catalog?page=1&size=1")
            .exchange()
            .expectStatus()
            .isOk()
            .returnResult(JsonNode.class)
            .getResponseBody();
    assertNotNull(result);
    assertTrue(result.path("success").asBoolean());
    assertFalse(result.has("errorMsg"));
    assertEquals(1, result.path("data").size());
    assertEquals(total, result.path("total").asInt());
  }
}
