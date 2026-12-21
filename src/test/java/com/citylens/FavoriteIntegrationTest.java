package com.citylens;

import static com.citylens.utils.RedisConstants.LOGIN_USER_KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.citylens.entity.Blog;
import com.citylens.entity.User;
import com.citylens.service.IBlogService;
import com.citylens.service.IUserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 真实会话通过 HTTP 和 MVC 鉴权。两个账号互不影响，收藏也不与点赞共享状态。 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citylens.reliability.scheduling-enabled=false",
      "citylens.payment.mock-enabled=true",
      "citylens.payment.sandbox-enabled=false",
      "citylens.analytics.enabled=false",
      "citylens.mq.enabled=false"
    })
class FavoriteIntegrationTest {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private IUserService users;
  @Autowired private IBlogService blogs;
  @Autowired private StringRedisTemplate redis;

  @Value("${local.server.port}")
  private int port;

  private final HttpClient client = HttpClient.newHttpClient();
  private final List<Account> accounts = new ArrayList<>();

  private record Account(long id, String token) {}

  @BeforeEach
  void isolatedDatabase() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
  }

  private Account session() {
    String token = UUID.randomUUID().toString();
    User user = new User().setPhone("t" + token.substring(0, 10)).setNickName("收藏读者");
    assertTrue(users.save(user));
    Account account = new Account(user.getId(), token);
    accounts.add(account);
    redis.opsForHash().put(LOGIN_USER_KEY + token, "id", String.valueOf(user.getId()));
    redis.expire(LOGIN_USER_KEY + token, Duration.ofMinutes(2));
    return account;
  }

  @AfterEach
  void cleanUp() {
    for (Account account : accounts) {
      redis.delete(LOGIN_USER_KEY + account.token());
      jdbc.update("DELETE FROM tb_user WHERE id=?", account.id());
    }
  }

  private JSONObject call(Account user, String path) throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/favorite/" + path))
            .timeout(Duration.ofSeconds(8));
    if (user != null) {
      request.header("authorization", user.token());
    }
    if (path.contains("?saved=")) {
      request.PUT(HttpRequest.BodyPublishers.noBody());
    }
    HttpResponse<String> response =
        client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(user == null ? 401 : 200, response.statusCode());
    if (user != null) {
      assertEquals("private, no-store", response.headers().firstValue("Cache-Control").orElse(""));
    }
    return JSONUtil.parseObj(response.body());
  }

  private JSONObject ok(Account user, String path) throws Exception {
    JSONObject result = call(user, path);
    assertTrue(result.getBool("success"), result.getStr("errorMsg"));
    return result;
  }

  @Test
  void requiresLoginAndRejectsInvalidTargetsAndUnboundedQueries() throws Exception {
    for (String path :
        List.of("list?type=shop", "status?type=blog&ids=4", "shop/4?saved=true")) {
      assertFalse(call(null, path).getBool("success"));
    }
    Account reader = session();
    for (String path :
        List.of(
            "shop/0?saved=true",
            "shop/4?saved=invalid",
            "blog/9223372036854775807?saved=true",
            "user/4?saved=true",
            "list?type=blog&page=0",
            "list?type=shop&size=51",
            "status?type=blog&ids=4,0",
            "status?type=shop&ids=9223372036854775808",
            "status?type=shop&ids=" + "4,".repeat(100) + "5")) {
      assertFalse(call(reader, path).getBool("success"), path);
    }
    assertEquals(0, ok(reader, "list?type=shop").getInt("total"));
  }

  @Test
  void favoritesArePrivateAndScopedByBothOwnerAndType() throws Exception {
    Account alice = session();
    Account bob = session();
    assertTrue(ok(alice, "shop/4?saved=true").getBool("data"));
    assertTrue(ok(alice, "blog/4?saved=true").getBool("data"));
    String other = "&userId=" + alice.id();
    assertEquals(0, ok(bob, "list?type=blog" + other).getInt("total"));
    assertTrue(ok(bob, "status?type=shop&ids=4" + other).getJSONArray("data").isEmpty());
    assertFalse(ok(bob, "blog/4?saved=false" + other).getBool("data"));
    JSONObject note = ok(alice, "list?type=blog").getJSONArray("data").getJSONObject(0);
    assertEquals(4, note.getInt("id"));
    assertEquals(4, note.getInt("shopId"));
    assertEquals(2, note.getInt("userId"));
    assertEquals("小碗加葱", note.getStr("name"));
    assertFalse(note.getBool("isLike"));
    assertFalse(note.containsKey("content"));
    assertFalse(note.containsKey("phone"));
    assertFalse(note.containsKey("password"));
    assertFalse(ok(alice, "blog/4?saved=false").getBool("data"));
    assertFalse(ok(alice, "blog/4?saved=false").getBool("data"));
    assertEquals(0, ok(alice, "list?type=blog").getInt("total"));
    assertEquals(1, ok(alice, "list?type=shop").getInt("total"));
  }

  @Test
  void replayKeepsOrderAndPaginationStableUntilRemovedAndSavedAgain() throws Exception {
    Account reader = session();
    ok(reader, "shop/4?saved=true");
    ok(reader, "shop/5?saved=true");
    ok(reader, "shop/4?saved=true");
    JSONObject first = ok(reader, "list?type=shop&size=1");
    assertEquals(2, first.getInt("total"));
    assertEquals(1, first.getJSONArray("data").size());
    JSONObject shop = first.getJSONArray("data").getJSONObject(0);
    assertEquals(5, shop.getInt("id"));
    assertTrue(shop.containsKey("typeId"));
    assertTrue(shop.containsKey("avgPrice"));
    JSONObject second = ok(reader, "list?type=shop&page=2&size=1");
    assertEquals(4, second.getJSONArray("data").getJSONObject(0).getInt("id"));
    JSONObject empty = ok(reader, "list?type=shop&page=3&size=1");
    assertEquals(2, empty.getInt("total"));
    assertTrue(empty.getJSONArray("data").isEmpty());
    assertEquals(
        "[4,5]", ok(reader, "status?type=shop&ids=5,7,4,4").getJSONArray("data").toString());
    ok(reader, "shop/4?saved=false");
    ok(reader, "shop/4?saved=true");
    JSONObject latest = ok(reader, "list?type=shop");
    assertEquals(4, latest.getJSONArray("data").getJSONObject(0).getInt("id"));
  }

  @Test
  void removedNoteLeavesNoDanglingFavoriteOrStaleTotal() throws Exception {
    Account reader = session();
    Blog note =
        new Blog()
            .setUserId(reader.id())
            .setShopId(4L)
            .setTitle("收藏测试")
            .setImages("")
            .setContent("即将删除的笔记");
    assertTrue(blogs.save(note));
    try {
      ok(reader, "blog/" + note.getId() + "?saved=true");
      assertEquals(1, ok(reader, "list?type=blog").getInt("total"));
    } finally {
      jdbc.update("DELETE FROM tb_blog WHERE id=?", note.getId());
    }
    assertEquals(0, ok(reader, "list?type=blog").getInt("total"));
    assertTrue(
        ok(reader, "status?type=blog&ids=" + note.getId()).getJSONArray("data").isEmpty());
  }
}
