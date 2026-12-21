package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.citylens.entity.User;
import com.citylens.service.IInboxService;
import com.citylens.service.IUserService;
import com.citylens.utils.RedisConstants;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** 请求实际经过 MVC 鉴权、异步连接和收件箱查询，验证浏览器能收到的 SSE 帧。 */
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "citylens.reliability.scheduling-enabled=false")
@Timeout(60)
class InboxStreamIntegrationTest {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private TransactionTemplate transactions;
  @Autowired private IInboxService inbox;
  @Autowired private IUserService users;

  @Value("${local.server.port}")
  private int port;

  private final String token = UUID.randomUUID().toString();
  private final String loginKey = RedisConstants.LOGIN_USER_KEY + token;
  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  private final ExecutorService readers = Executors.newVirtualThreadPerTaskExecutor();
  private Long recipient;
  private Long sender;

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    recipient = createUser("消息订阅者");
    sender = createUser("消息发送者");
    redis.opsForHash().put(loginKey, "id", recipient.toString());
    redis.expire(loginKey, Duration.ofMinutes(2));
  }

  private Long createUser(String nickname) {
    String phone = "13" + ThreadLocalRandom.current().nextInt(100000000, 1000000000);
    User user = new User().setPhone(phone).setNickName(nickname);
    assertTrue(users.save(user));
    return user.getId();
  }

  @AfterEach
  void cleanUp() {
    // 各测试先关闭所有响应体，释放阻塞中的读操作，再回收线程、令牌和本次独占的数据库记录。
    readers.shutdownNow();
    client.shutdownNow();
    if (recipient != null) {
      redis.delete(loginKey);
      jdbc.update("DELETE FROM tb_inbox WHERE recipient_id IN (?,?)", recipient, sender);
      jdbc.update("DELETE FROM tb_inbox_lock WHERE recipient_id IN (?,?)", recipient, sender);
      jdbc.update("DELETE FROM tb_user WHERE id IN (?,?)", recipient, sender);
    }
  }

  @Test
  void bothPagesReceiveLiveMessagesAndStopAfterLogout() throws Exception {
    long archived = send("history");
    // 第一页从头补读，第二页未传游标，只接收连接建立后的增量。两页共用同一枚登录令牌。
    try (Stream first = subscribe("?after=0", null);
        Stream second = subscribe("", null)) {
      first.ready(0, 1);
      first.expectMessage(archived);
      second.ready(archived, 1);
      long live = send("live");
      first.expectMessage(live);
      second.expectMessage(live);

      // 真实调用退出接口，等它返回后立即提交新消息。必须读到流结束，单纯暂时没收到消息不算通过。
      HttpResponse<String> logout =
          client.send(
              request("/user/logout")
                  .header("authorization", token)
                  .POST(HttpRequest.BodyPublishers.noBody())
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, logout.statusCode());
      assertTrue(JSONUtil.parseObj(logout.body()).getBool("success"));
      assertFalse(redis.hasKey(loginKey));
      send("after-logout");
      assertEquals(3, inbox.unread(recipient));
      assertNull(first.next());
      assertNull(second.next());
      assertDenied(token);
    }
  }

  @Test
  void lastEventIdReplaysEveryMissedMessageAcrossBatchesThenResumesLiveDelivery() throws Exception {
    long cursor;
    try (Stream original = subscribe("?after=0", null)) {
      original.ready(0, 0);
      cursor = send("before-disconnect");
      original.expectMessage(cursor);
    }
    // 断线时产生超过一页的消息，并混入别人的记录。用数据库实际主键验证顺序，不假定编号连续。
    transactions.executeWithoutResult(
        tx -> {
          for (int i = 0; i < 23; i++) {
            inbox.send("FOLLOW", "offline:" + i, recipient, sender, sender, sender);
            inbox.send("FOLLOW", "offline:" + i, sender, recipient, recipient, recipient);
          }
        });
    List<Long> missed =
        jdbc.queryForList(
            "SELECT id FROM tb_inbox WHERE recipient_id=? AND id>? ORDER BY id",
            Long.class,
            recipient,
            cursor);
    assertEquals(23, missed.size());
    try (Stream resumed = subscribe("", cursor)) {
      resumed.ready(cursor, 24);
      for (long id : missed) {
        resumed.expectMessage(id);
      }
      // 最后一条只在重连后发送。如果补读阶段重复了任何消息，下一帧的 ID 就不可能匹配。
      resumed.expectMessage(send("after-reconnect"));
    }
  }

  @Test
  void anonymousSubscriptionIsUnauthorized() throws Exception {
    assertDenied(null);
  }

  private long send(String event) {
    // SSE 查询运行在另一个线程，必须提交事务才能观察到消息，不能用测试类统一回滚来隔离。
    transactions.executeWithoutResult(
        tx -> inbox.send("FOLLOW", event, recipient, sender, sender, sender));
    return jdbc.queryForObject(
        "SELECT id FROM tb_inbox WHERE recipient_id=? AND event_key=?",
        Long.class,
        recipient,
        event);
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .timeout(Duration.ofSeconds(8));
  }

  private void assertDenied(String credential) throws Exception {
    HttpRequest.Builder request = request("/inbox/events").header("Accept", "text/event-stream");
    if (credential != null) {
      request.header("authorization", credential);
    }
    HttpResponse<InputStream> response =
        client.send(request.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
    try (InputStream body = response.body()) {
      assertEquals(401, response.statusCode());
    }
  }

  private Stream subscribe(String query, Long lastId) throws Exception {
    HttpRequest.Builder request =
        request("/inbox/events" + query)
            .header("authorization", token)
            .header("Accept", "text/event-stream");
    if (lastId != null) {
      request.header("Last-Event-ID", lastId.toString());
    }
    HttpResponse<InputStream> response =
        client.send(request.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
    try {
      assertEquals(200, response.statusCode());
      assertTrue(
          response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
      return new Stream(response.body());
    } catch (AssertionError error) {
      response.body().close();
      throw error;
    }
  }

  private record Frame(String event, long id, JSONObject data) {}

  private final class Stream implements AutoCloseable {
    private final InputStream body;
    private final BufferedReader reader;

    private Stream(InputStream body) {
      this.body = body;
      reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
    }

    private void ready(long cursor, int unread) throws Exception {
      Frame frame = next();
      assertNotNull(frame);
      assertEquals("ready", frame.event());
      assertEquals(cursor, frame.id());
      assertEquals(unread, frame.data().getInt("unread"));
    }

    private void expectMessage(long id) throws Exception {
      Frame frame = next();
      assertNotNull(frame);
      assertEquals("inbox", frame.event());
      assertEquals(id, frame.id());
      assertEquals(id, frame.data().getLong("id"));
      assertEquals("FOLLOW", frame.data().getStr("kind"));
      assertEquals(sender, frame.data().getLong("actor_id"));
      assertEquals(sender, frame.data().getLong("target_id"));
    }

    private Frame next() throws Exception {
      // HttpRequest 的超时只约束响应头。额外限制每帧的等待时间，服务端漏发或未关闭都要明确失败。
      return readers.submit(this::readFrame).get(10, TimeUnit.SECONDS);
    }

    private Frame readFrame() throws IOException {
      String event = "";
      String id = "";
      StringBuilder data = new StringBuilder();
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.startsWith("event:")) {
          event = line.substring(6).trim();
        } else if (line.startsWith("id:")) {
          id = line.substring(3).trim();
        } else if (line.startsWith("data:")) {
          data.append(line.substring(5).trim());
        } else if (line.isEmpty()) {
          // 每个空行结束一帧。忽略心跳注释，只把可交给页面处理的数据事件返回给断言。
          if (!data.isEmpty()) {
            return new Frame(event, Long.parseLong(id), JSONUtil.parseObj(data.toString()));
          }
          event = "";
          id = "";
        }
      }
      return null;
    }

    @Override
    public void close() throws IOException {
      // 直接关闭底层响应流，即使另一个线程正阻塞在 readLine，也无需等待 BufferedReader 的锁。
      body.close();
    }
  }
}
