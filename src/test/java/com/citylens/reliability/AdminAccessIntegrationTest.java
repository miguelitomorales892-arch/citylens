package com.citylens.reliability;

import static com.citylens.utils.RedisConstants.LOGIN_USER_KEY;
import static com.citylens.utils.RedisConstants.LOGIN_USER_TTL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.client.RestTestClient;

/** 隔离库中的登录会话走真实 HTTP、Redis、MVC 拦截器与门店授权表。 */
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citylens.reliability.scheduling-enabled=false",
      "citylens.catalog-admin-ids=9007199254740993"
    })
class AdminAccessIntegrationTest {
  private static final String ADMIN_ID = "9007199254740993";
  private final List<String> keys = new ArrayList<>();
  @Autowired private RestTestClient http;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;

  @BeforeEach
  void guard() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
  }

  private String session(String id) {
    String token = UUID.randomUUID().toString();
    String key = LOGIN_USER_KEY + token;
    keys.add(key);
    redis.opsForHash().put(key, "id", id);
    redis.expire(key, Duration.ofMinutes(2));
    return token;
  }

  @AfterEach
  void forgetSessions() {
    if (!keys.isEmpty()) {
      redis.delete(keys);
    }
  }

  @Test
  void refreshUsesTheExistingLoginHashAndTtlWithoutRenewingInvalidSessions() {
    String token = session(ADMIN_ID);
    String key = LOGIN_USER_KEY + token;
    redis.opsForHash().putAll(key, Map.of("nickName", "测试用户", "icon", "/avatars/1"));
    http.get()
        .uri("/user/me")
        .header("authorization", token)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .jsonPath("$.data.nickName")
        .isEqualTo("测试用户")
        .jsonPath("$.data.icon")
        .isEqualTo("/avatars/1");
    long seconds = redis.getExpire(key);
    long expected = Duration.ofMinutes(LOGIN_USER_TTL).toSeconds();
    assertTrue(seconds > expected - 60 && seconds <= expected);
    String invalid = session("0");
    http.get()
        .uri("/user/me")
        .header("authorization", invalid)
        .exchange()
        .expectStatus()
        .isUnauthorized();
    long invalidSeconds = redis.getExpire(LOGIN_USER_KEY + invalid);
    assertTrue(invalidSeconds > 0 && invalidSeconds <= 120);
    redis.delete(key);
    http.get()
        .uri("/user/me")
        .header("authorization", token)
        .exchange()
        .expectStatus()
        .isUnauthorized();
  }

  @Test
  void publicDiscoveryAndProtectedSessionUseTheSameNonCachedPermission() {
    http.get().uri("/admin/session").exchange().expectStatus().isUnauthorized();
    http.get()
        .uri("/voucher/manage/capabilities")
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .valueEquals("Cache-Control", "private, no-store")
        .expectBody()
        .jsonPath("$.data.can_create_voucher")
        .isEqualTo(false);
    String token = session(ADMIN_ID);
    http.get()
        .uri("/admin/session")
        .header("authorization", token)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .valueEquals("Cache-Control", "no-store")
        .expectBody()
        .jsonPath("$.data.admin")
        .isEqualTo(true)
        .jsonPath("$.data.userId")
        .isEqualTo(ADMIN_ID);
    http.get()
        .uri("/voucher/manage/capabilities")
        .header("authorization", token)
        .exchange()
        .expectBody()
        .jsonPath("$.data.can_create_voucher")
        .isEqualTo(true);
    http.get()
        .uri("/ops/outbox?size=1")
        .header("authorization", token)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .jsonPath("$.success")
        .isEqualTo(true);
    redis.delete(LOGIN_USER_KEY + token);
    assertRejected(token, 401);
  }

  @Test
  void neitherCustomersNorAuthorizedShopOperatorsArePlatformAdmins() {
    String customer = session("9007199254740992");
    assertRejected(customer, 403);
    long staffId = ThreadLocalRandom.current().nextLong(7000000000L, 9000000000L);
    String operator = session(Long.toString(staffId));
    Long shop = jdbc.queryForObject("SELECT MIN(id) FROM tb_shop", Long.class);
    jdbc.update("INSERT INTO tb_shop_operator(shop_id,user_id) VALUES(?,?)", shop, staffId);
    try {
      http.get()
          .uri("/merchant/shops")
          .header("authorization", operator)
          .exchange()
          .expectStatus()
          .isOk()
          .expectBody()
          .jsonPath("$.data.length()")
          .isEqualTo(1);
      assertRejected(operator, 403);
    } finally {
      jdbc.update("DELETE FROM tb_shop_operator WHERE shop_id=? AND user_id=?", shop, staffId);
    }
  }

  private void assertRejected(String token, int status) {
    http.get()
        .uri("/voucher/manage/capabilities")
        .header("authorization", token)
        .exchange()
        .expectBody()
        .jsonPath("$.data.can_create_voucher")
        .isEqualTo(false);
    for (String path : List.of("/admin/session", "/ops/outbox", "/ops/activity", "/ops/visitors")) {
      http.get()
          .uri(path)
          .header("authorization", token)
          .exchange()
          .expectStatus()
          .isEqualTo(status)
          .expectHeader()
          .valueEquals("Cache-Control", "no-store");
    }
    for (String path : List.of("/shop", "/voucher", "/voucher/seckill", "/ops/consistency")) {
      http.post()
          .uri(path)
          .header("authorization", token)
          .body(Map.of())
          .exchange()
          .expectStatus()
          .isEqualTo(status);
    }
    http.put()
        .uri("/shop")
        .header("authorization", token)
        .body(Map.of())
        .exchange()
        .expectStatus()
        .isEqualTo(status);
  }
}
