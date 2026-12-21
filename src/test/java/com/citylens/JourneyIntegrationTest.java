package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.citylens.entity.Shop;
import com.citylens.entity.Voucher;
import com.citylens.service.IShopService;
import com.citylens.service.IVoucherService;
import com.citylens.utils.RedisConstants;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 两个独立账号走真实 HTTP 登录和业务接口，直接写库只用于准备商品、店员授权和清理。 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citylens.reliability.scheduling-enabled=false",
      "citylens.payment.mock-enabled=true",
      "citylens.payment.sandbox-enabled=false",
      "citylens.analytics.enabled=false",
      "citylens.mq.enabled=false"
    })
@Timeout(60)
class JourneyIntegrationTest {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private IShopService shops;
  @Autowired private IVoucherService vouchers;

  @Value("${local.server.port}")
  private int port;

  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  private final List<String> phones = new ArrayList<>();
  private final List<String> keys = new ArrayList<>();
  private Long shopId;
  private Long voucherId;
  private Long blogId;

  private record Account(long id, String token) {}

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    Shop shop =
        new Shop()
            .setTypeId(1L)
            .setName("端到端测试门店")
            .setAddress("测试地址")
            .setImages("")
            .setX(121.0)
            .setY(31.0)
            .setSold(0)
            .setComments(0)
            .setScore(45);
    assertTrue(shops.save(shop));
    shopId = shop.getId();
  }

  private Account login() throws Exception {
    // 每次使用未注册过的手机号。只从测试 Redis 取得本地模拟短信，发码、核销验证码和建会话均走接口。
    String phone = "13" + ThreadLocalRandom.current().nextInt(100000000, 1000000000);
    assertEquals(
        0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_user WHERE phone=?", Integer.class, phone));
    phones.add(phone);
    String codeKey = RedisConstants.LOGIN_CODE_KEY + phone;
    keys.add(codeKey);
    keys.add("limit:code-phone:" + phone);
    keys.add("limit:login-phone:" + phone);
    post(null, "/user/code?phone=" + phone, null);
    String code = redis.opsForValue().get(codeKey);
    assertNotNull(code);
    String token = post(null, "/user/login", Map.of("phone", phone, "code", code)).getStr("data");
    keys.add(RedisConstants.LOGIN_USER_KEY + token);
    assertFalse(redis.hasKey(codeKey));
    long id = request(token, "GET", "/user/me", null, true).getJSONObject("data").getLong("id");
    return new Account(id, token);
  }

  @Test
  void phoneLoginToPaidVoucherAndSingleStoreRedemption() throws Exception {
    Account buyer = login();
    Account clerk = login();
    jdbc.update("INSERT INTO tb_shop_operator(shop_id,user_id) VALUES(?,?)", shopId, clerk.id());
    Voucher voucher =
        new Voucher()
            .setShopId(shopId)
            .setTitle("端到端普通券")
            .setRules("仅限认证店员核销")
            .setType(0)
            .setStatus(1)
            .setPayValue(1200L)
            .setActualValue(2000L);
    assertTrue(vouchers.save(voucher));
    voucherId = voucher.getId();
    // 重复下单应该回到原订单，付款前不能签发核销码，其他登录账号也无法查看买家的订单。
    String create = "/voucher-order/ordinary/" + voucherId;
    long order = post(buyer, create, null).getLong("data");
    assertEquals(order, post(buyer, create, null).getLong("data"));
    String path = "/voucher-order/" + order;
    assertEquals(1, get(buyer, path).getJSONObject("data").getInt("status"));
    request(clerk.token(), "GET", path, null, false);
    request(buyer.token(), "POST", path + "/credential", null, false);

    // 模拟支付通知重放后仍为一次入账。持券人与核销员使用不同令牌，不能靠提供店铺编号取得核销权限。
    post(buyer, path + "/pay/simulate?scenario=SUCCESS", null);
    post(buyer, path + "/pay/simulate?scenario=SUCCESS", null);
    assertEquals(2, get(buyer, path).getJSONObject("data").getInt("status"));
    String credential = post(buyer, path + "/credential", null).getStr("data");
    Map<String, Object> scan = Map.of("shopId", shopId, "token", credential);
    request(buyer.token(), "POST", "/voucher-order/redeem", scan, false);
    post(clerk, "/voucher-order/redeem", scan);
    request(clerk.token(), "POST", "/voucher-order/redeem", scan, false);
    assertEquals(3, get(buyer, path).getJSONObject("data").getInt("status"));
    JSONArray history = get(buyer, path + "/history").getJSONArray("data");
    assertEquals(3, history.size());
    for (int i = 0; i < 3; i++) {
      assertEquals(i + 1, history.getJSONObject(i).getInt("to_status"));
    }
  }

  @Test
  void publishedBlogCommentAndReplyReachTheCorrectInbox() throws Exception {
    Account author = login();
    Account reader = login();
    blogId =
        post(author, "/blog", Map.of("shopId", shopId, "title", "探店", "content", "欢迎交流"))
            .getLong("data");
    // 读者评论通知笔记作者。重复请求点赞只产生一条新通知，作者未读总数应为两条。
    long root = comment(reader, 0, "能停车吗");
    String like = "/blog/like/" + blogId + "/state?liked=true";
    request(reader.token(), "PUT", like, null, true);
    request(reader.token(), "PUT", like, null, true);
    assertEquals(2L, get(author, "/inbox/unread").getLong("data"));
    assertEquals(reader.id(), notification(author, "LIKE").getLong("actor_id"));
    JSONObject message = notification(author, "COMMENT");
    assertEquals(root, message.getLong("source_id"));
    assertEquals(reader.id(), message.getLong("actor_id"));
    String markRead = "/inbox/" + message.getLong("id") + "/read";
    request(reader.token(), "PUT", markRead, null, false);
    request(author.token(), "PUT", markRead, null, true);
    request(author.token(), "PUT", markRead, null, true);
    assertEquals(1L, get(author, "/inbox/unread").getLong("data"));

    // 作者回复后由读者打开站内信，沿消息中的笔记和楼层编号回查原内容。删除回复后旧通知仍保留。
    long reply = comment(author, root, "门口有停车位");
    JSONObject received = notification(reader, "REPLY");
    assertEquals(author.id(), received.getLong("actor_id"));
    assertEquals(reply, received.getLong("source_id"));
    assertEquals(1, received.getInt("available"));
    String thread = "/blog-comments?blogId=" + received.getLong("target_id") + "&rootId=" + root;
    JSONObject row = get(reader, thread).getJSONArray("data").getJSONObject(0);
    assertEquals(reply, row.getLong("id"));
    assertEquals("门口有停车位", row.getStr("content"));
    request(author.token(), "DELETE", "/blog-comments/" + reply, null, true);
    assertEquals(0, notification(reader, "REPLY").getInt("available"));
  }

  private long comment(Account writer, long parent, String text) throws Exception {
    return post(
            writer, "/blog-comments", Map.of("blogId", blogId, "answerId", parent, "content", text))
        .getLong("data");
  }

  private JSONObject notification(Account user, String kind) throws Exception {
    JSONArray rows = get(user, "/inbox?kind=" + kind).getJSONArray("data");
    assertEquals(1, rows.size());
    JSONObject message = rows.getJSONObject(0);
    assertEquals(kind, message.getStr("kind"));
    assertEquals(blogId, message.getLong("target_id"));
    return message;
  }

  private JSONObject get(Account user, String path) throws Exception {
    return request(user.token(), "GET", path, null, true);
  }

  private JSONObject post(Account user, String path, Object body) throws Exception {
    return request(user == null ? null : user.token(), "POST", path, body, true);
  }

  private JSONObject request(String token, String method, String path, Object body, boolean success)
      throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(8))
            .header("Content-Type", "application/json");
    if (token != null) {
      builder.header("authorization", token);
    }
    var payload =
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(JSONUtil.toJsonStr(body));
    HttpResponse<String> response =
        client.send(builder.method(method, payload).build(), HttpResponse.BodyHandlers.ofString());
    // 同时检查 HTTP 与业务结果，失败时不把验证码、登录密钥和核销凭证写入测试报告。
    assertEquals(200, response.statusCode(), method + " " + path);
    JSONObject json = JSONUtil.parseObj(response.body());
    assertEquals(success, json.getBool("success"), () -> path + " " + json.getStr("errorMsg"));
    return json;
  }

  @AfterEach
  void cleanUp() {
    client.shutdownNow();
    if (shopId == null) {
      return;
    }
    // HTTP 请求运行在独立线程，不能用测试方法的事务回滚。只按本次新建门店、券和账号清理。
    if (voucherId != null) {
      for (long id :
          jdbc.queryForList(
              "SELECT id FROM tb_voucher_order WHERE voucher_id=?", Long.class, voucherId)) {
        jdbc.update("DELETE FROM tb_voucher_redemption WHERE order_id=?", id);
        jdbc.update("DELETE FROM tb_channel_payment WHERE order_id=?", id);
        jdbc.update("DELETE FROM tb_order_transition WHERE order_id=?", id);
        jdbc.update("DELETE FROM tb_business_outbox WHERE aggregate_id=?", id);
      }
      jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", voucherId);
      jdbc.update("DELETE FROM tb_ordinary_order_slot WHERE voucher_id=?", voucherId);
      jdbc.update("DELETE FROM tb_voucher WHERE id=?", voucherId);
    }
    if (blogId != null) {
      jdbc.update("DELETE FROM tb_blog_comments WHERE blog_id=?", blogId);
      jdbc.update("DELETE FROM tb_blog_like WHERE blog_id=?", blogId);
      jdbc.update("DELETE FROM tb_blog WHERE id=?", blogId);
      keys.add("blog:liked:" + blogId);
      keys.add("social:version:LIKE:" + blogId);
    }
    for (String phone : phones) {
      for (long id : jdbc.queryForList("SELECT id FROM tb_user WHERE phone=?", Long.class, phone)) {
        jdbc.update("DELETE FROM tb_inbox WHERE recipient_id=?", id);
        jdbc.update("DELETE FROM tb_inbox_lock WHERE recipient_id=?", id);
        jdbc.update("DELETE FROM tb_business_outbox WHERE user_id=?", id);
        jdbc.update("DELETE FROM tb_social_revision WHERE user_id=?", id);
        jdbc.update("DELETE FROM tb_user WHERE id=? AND phone=?", id, phone);
        keys.add("limit:comment-user:" + id);
        keys.add("limit:order-read:" + id);
      }
    }
    jdbc.update("DELETE FROM tb_shop_operator WHERE shop_id=?", shopId);
    jdbc.update("DELETE FROM tb_shop WHERE id=?", shopId);
    if (!keys.isEmpty()) {
      redis.delete(keys);
    }
  }
}
