package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.analytics.BehaviorEvent;
import com.citylens.dto.Result;
import com.citylens.service.IBehaviorAggregationService;
import com.citylens.service.IVisitorStatsService;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 浏览器匿名标识代表浏览环境，登录编号代表账号，两种口径各自去重。 */
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "citylens.reliability.scheduling-enabled=false")
class VisitorIntegrationTest {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final String BROWSER_A = "1".repeat(32);
  private static final String BROWSER_B = "2".repeat(32);
  private static final String BROWSER_C = "3".repeat(32);

  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private IBehaviorAggregationService aggregation;
  @Autowired private IVisitorStatsService visitors;

  @Value("${local.server.port}")
  private int port;

  @BeforeEach
  void guard() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
  }

  @Test
  void repeatedVisitorsAcrossMidnightAreDeduplicatedByBrowserOrAccount() {
    long shop = ThreadLocalRandom.current().nextLong(810000000000L, 890000000000L);
    LocalDate today = LocalDate.now(SHANGHAI);
    LocalDate yesterday = today.minusDays(1);
    LocalDate first = today.minusDays(2);
    long midnight = yesterday.atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
    long startToday = today.atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
    String prefix = "uv:anonymous:" + shop + ":";
    List<String> keys = List.of(prefix + first, prefix + yesterday, prefix + today);
    try {
      // 第一天同一浏览器访问两次后登录。重复消费首条事件不增加 PV，另一次真实刷新应计入 PV。
      BehaviorEvent original = visit(shop, midnight - 3, BROWSER_A, null);
      aggregation.accept(original);
      visit(shop, midnight - 2, BROWSER_A, null);
      visit(shop, midnight - 1, null, 101L);

      // 上海时间 00:00 属于第二天。设备 A 跨日访问，另一设备 B 到访，两个设备登录同一账号。
      visit(shop, midnight, BROWSER_A, null);
      visit(shop, midnight + 1, BROWSER_B, null);
      visit(shop, midnight + 2, null, 101L);
      visit(shop, midnight + 3, null, 101L);
      visit(shop, midnight + 4, null, 102L);

      // 第三天有重复设备 B 和新设备 C。使用当天零点，即便测试恰好跨日运行也不会写入未来时间。
      visit(shop, startToday, BROWSER_B, null);
      visit(shop, startToday, BROWSER_C, null);
      visit(shop, startToday, null, 102L);
      assertSummary(shop, first, 1, 3, 1, 1);
      assertSummary(shop, yesterday, 1, 5, 2, 2);
      assertSummary(shop, today, 1, 3, 2, 1);
      // 三天匿名 UV 分别为 1、2、2，整周合并只有 A、B、C。登录账号也要跨天去重成 2 个。
      assertSummary(shop, today, 7, 11, 3, 2);
      assertEquals(3L, redis.opsForHyperLogLog().size(keys.toArray(String[]::new)));
      for (String key : keys) {
        assertTrue(redis.getExpire(key) > 0, "每日访客键必须有有效期");
      }
      // 估算副本丢失时，以数据库中已提交的访问事实为准，不能把零误当作精确访问人数。
      assertTrue(redis.delete(prefix + today));
      Map<String, Object> fallback = visitors.summary(shop, today, 1).getData();
      assertEquals(2L, ((Number) fallback.get("anonymous_uv")).longValue());
      assertEquals(false, fallback.get("estimate_available"));
    } finally {
      // 每条事件都要提交后再检查真实的 Redis 统计，因此只清理本次专用店铺的三天数据。
      redis.delete(keys);
      jdbc.update("DELETE FROM tb_shop_visit_user WHERE shop_id=?", shop);
      jdbc.update("DELETE FROM tb_shop_heat_bucket WHERE shop_id=?", shop);
      jdbc.update("DELETE FROM tb_behavior_event WHERE shop_id=?", shop);
    }
  }

  private BehaviorEvent visit(long shop, long time, String browser, Long user) {
    BehaviorEvent event =
        BehaviorEvent.current(
            UUID.randomUUID().toString(), shop, user, "VISIT", time, "SHOP", shop, browser);
    aggregation.accept(event);
    return event;
  }

  private void assertSummary(
      long shop, LocalDate end, int days, long pv, long anonymous, long logged) {
    Result<Map<String, Object>> result = visitors.summary(shop, end, days);
    assertTrue(result.getSuccess(), result.getErrorMsg());
    Map<String, Object> data = result.getData();
    assertEquals(pv, ((Number) data.get("pv")).longValue());
    assertEquals(logged, ((Number) data.get("logged_uv")).longValue());
    long exact = ((Number) data.get("anonymous_uv")).longValue();
    long estimate = ((Number) data.get("anonymous_estimate")).longValue();
    assertEquals(anonymous, exact);
    // 只要求这组固定的小样本误差为零。HyperLogLog 是近似算法，不能据此推断大样本也完全相等。
    assertEquals(0, Math.abs(estimate - exact), "精确值=" + exact + "，估算值=" + estimate);
    assertEquals(0L, ((Number) data.get("absolute_error")).longValue());
    assertEquals(0.0, ((Number) data.get("relative_error")).doubleValue());
  }

  @Test
  void anonymousShopVisitIssuesHttpOnlyCookieAndReusesValidLowercaseHex() throws Exception {
    // 真实访问店铺成功后检查响应头，随后按浏览器行为回传 Cookie。有效值不会重复签发或延长期限。
    try (HttpClient client =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
      HttpCookie first = issuedCookie(visitShop(client, null));
      assertTrue(visitShop(client, first.getValue()).isEmpty());
      assertTrue(visitShop(client, "0731528789abcdef0731528789abcdef").isEmpty());
      HttpCookie replacement = issuedCookie(visitShop(client, "A".repeat(32)));
      assertNotEquals(first.getValue(), replacement.getValue());
    }
  }

  private List<HttpCookie> visitShop(HttpClient client, String value) throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/shop/1"))
            .timeout(Duration.ofSeconds(8));
    if (value != null) {
      request.header("Cookie", "citylens_vid=" + value);
    }
    HttpResponse<String> response =
        client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode());
    // 容器同时发送 Expires 和 Max-Age。HttpCookie 可能从秒级 Expires 倒算剩余时间，
    // 跨秒时少一秒。直接检查响应中声明的有效期，同时确认 SameSite 没有被代理或容器丢弃。
    for (String raw : response.headers().allValues("Set-Cookie")) {
      if (raw.startsWith("citylens_vid=")) {
        assertTrue(raw.contains("Max-Age=" + Duration.ofDays(30).toSeconds() + ";"));
        assertTrue(raw.contains("SameSite=Lax"));
      }
    }
    return response.headers().allValues("Set-Cookie").stream()
        .flatMap(raw -> HttpCookie.parse(raw).stream())
        .filter(cookie -> "citylens_vid".equals(cookie.getName()))
        .toList();
  }

  private HttpCookie issuedCookie(List<HttpCookie> issued) {
    assertEquals(1, issued.size());
    HttpCookie cookie = issued.getFirst();
    assertTrue(cookie.isHttpOnly());
    assertTrue(cookie.getValue().matches("[a-f0-9]{32}"));
    return cookie;
  }
}
