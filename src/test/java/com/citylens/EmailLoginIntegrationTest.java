package com.citylens;

import static com.citylens.utils.RedisConstants.LOGIN_USER_KEY;
import static com.citylens.utils.RedisConstants.LOGIN_USER_TTL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import com.citylens.auth.VerificationSender;
import com.citylens.config.LoginRedis;
import com.citylens.config.LoginRedis.Step;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.client.RestTestClient;
import tools.jackson.databind.JsonNode;

/** 只有发件通道被替换，请求仍经过真实的 HTTP、登录拦截器、MySQL 和 Redis。 */
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"citylens.reliability.scheduling-enabled=false", "spring.data.redis.database=2"})
class EmailLoginIntegrationTest {
  @Autowired private RestTestClient http;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private LoginRedis loginRedis;
  @MockitoBean private VerificationSender sender;

  // 每次测试都使用保留域名和随机收件地址。只在发送边界收信，不从 Redis 取出或打印验证码。
  private final String email = "test-" + UUID.randomUUID() + "@example.org";
  private final LinkedBlockingQueue<String> mailbox = new LinkedBlockingQueue<>();
  private final Set<String> keys = ConcurrentHashMap.newKeySet();
  private boolean isolated;

  @BeforeEach
  void prepareMailbox() {
    // 真实 HTTP 请求不参与测试线程的事务，不能寄希望于 @Transactional 自动回滚。
    // 先确认隔离库，再记录要清理的键。2 号库专供邮箱回归，避免正常登录和并发测试共用 IP 配额。
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    isolated = true;
    keys.add("limit:auth-ip:127.0.0.1");
    keys.add("limit:auth-ip:0:0:0:0:0:0:0:1");
    redis.delete(keys);
    for (String purpose : List.of("LOGIN", "BIND")) {
      keys.add("email:code:" + purpose + ":" + email);
      keys.add("email:cooldown:" + purpose + ":" + email);
    }
    doAnswer(
            invocation -> {
              assertEquals(email, invocation.getArgument(0, String.class));
              mailbox.add(invocation.getArgument(1, String.class));
              return null;
            })
        .when(sender)
        .send(anyString(), anyString());
  }

  @AfterEach
  void clearFixtures() {
    if (isolated) {
      // 这里只移除本次随机地址和测试令牌。原有手机账号、其他邮箱和其他 Redis 库均不清空。
      jdbc.update("DELETE FROM tb_user_email WHERE email=?", email);
      redis.delete(keys);
    }
  }

  @Test
  void bindingBelongsToTheRequestingAccountAndLoginRestoresItsIdentity() {
    // 隔离库的 1、2 号用户均已有手机号。绑定必须同时证明邮箱所有权和当前登录身份。
    String owner = phoneSession(1);
    String other = phoneSession(2);
    assertFalse(send("BIND", null).path("success").asBoolean());
    assertTrue(mailbox.isEmpty());
    assertFalse(bindingStatus(owner));
    String bindCode = receive("BIND", owner);
    Map<String, String> form = Map.of("email", email, "code", bindCode);
    request("bind", form, null).exchange().expectStatus().isUnauthorized();
    assertFalse(post("bind", form, other).path("success").asBoolean());
    assertFalse(login(bindCode));
    assertTrue(post("bind", form, owner).path("success").asBoolean());
    assertTrue(bindingStatus(owner));
    assertFalse(bindingStatus(other));
    assertEquals(
        1L,
        jdbc.queryForObject("SELECT user_id FROM tb_user_email WHERE email=?", Long.class, email));

    // 新邮箱登录签发的令牌要能通过原有 /user/me，且对应原账号，避免仅检查接口返回成功。
    String code = receive("LOGIN", null);
    JsonNode signedIn = post("login", Map.of("email", email, "code", code), null);
    assertTrue(signedIn.path("success").asBoolean());
    String token = signedIn.path("data").asString();
    // 首次读取会续期，必须在 /user/me 之前检查签发时的有效期。
    String key = LOGIN_USER_KEY + token;
    long ttl = redis.getExpire(key);
    long expected = TimeUnit.MINUTES.toSeconds(LOGIN_USER_TTL);
    assertTrue(ttl > expected - 10 && ttl <= expected);
    assertEquals("1", redis.opsForHash().get(key, "id"));
    assertFalse(redis.opsForHash().hasKey(key, "phone"));
    assertFalse(redis.opsForHash().hasKey(key, "email"));
    JsonNode me = body(http.get().uri("/user/me").header("Authorization", token));
    assertTrue(me.path("success").asBoolean());
    assertEquals(1L, me.path("data").path("id").asLong());
    assertFalse(login(code));
  }

  @Test
  void invalidExpiryAndCollisionDoNotLeaveOrOverwriteSessions() {
    String key = LOGIN_USER_KEY + UUID.randomUUID();
    keys.add(key);
    List<String> target = List.of(key);
    assertThrows(
        LoginRedis.Unavailable.class,
        () -> loginRedis.execute(Step.SESSION, target, "invalid", "id", "1"));
    assertFalse(redis.hasKey(key));
    assertEquals(1, loginRedis.execute(Step.SESSION, target, "60", "id", "1"));
    assertThrows(
        LoginRedis.Unavailable.class,
        () -> loginRedis.execute(Step.SESSION, target, "120", "id", "2"));
    assertEquals("1", redis.opsForHash().get(key, "id"));
    long ttl = redis.getExpire(key);
    assertTrue(ttl > 0 && ttl <= 60);
  }

  @Test
  void anExistingBindingCannotBeReplacedOrClaimedByAnotherUser() {
    // 一人只允许首次绑定。这里直接预置关联，让其他用户的请求不受上一轮发码冷却影响。
    bindFixture();
    assertFalse(send("BIND", phoneSession(2)).path("success").asBoolean());
    Map<String, String> different = Map.of("email", "other-" + email, "purpose", "BIND");
    assertFalse(post("code", different, phoneSession(1)).path("success").asBoolean());
    assertTrue(mailbox.isEmpty());
  }

  @Test
  void ipLimitAlsoAppliesToRequestsWithInvalidInput() {
    // 源地址限流应在控制器之前生效。即使每次都换一个错误地址，第三十一次也要返回 429。
    for (int i = 0; i < 30; i++) {
      Map<String, String> invalid = Map.of("email", "invalid-" + i, "purpose", "LOGIN");
      assertFalse(post("code", invalid, null).path("success").asBoolean());
    }
    request("code", Map.of("email", email, "purpose", "LOGIN"), null)
        .exchange()
        .expectStatus()
        .isEqualTo(429);
    assertTrue(mailbox.isEmpty());
  }

  @Test
  void unboundMailDoesNotRevealRegistrationOrCreateAnAccount() {
    // 未绑定时也返回统一的接收结果，但不能真正发信、创建登录凭证或自动注册。
    JsonNode response = send("LOGIN", null);
    assertTrue(response.path("success").asBoolean());
    assertTrue(mailbox.isEmpty());
    assertFalse(redis.hasKey(loginKey()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_user_email WHERE email=?", Integer.class, email));
  }

  @Test
  void resendRespectsCooldownAndReplacesThePreviousCode() {
    String first = loginCode();
    String cooldown = "email:cooldown:LOGIN:" + email;
    long remaining = redis.getExpire(cooldown, TimeUnit.SECONDS);
    assertTrue(remaining > 0 && remaining <= 60);
    assertFalse(send("LOGIN", null).path("success").asBoolean());
    assertTrue(mailbox.isEmpty());

    // 只移除冷却键来模拟一分钟已过，首封邮件仍在两分钟有效期内。重发要让旧码立即失效。
    redis.delete(cooldown);
    String second = receive("LOGIN", null);
    assertFalse(login(first));
    assertTrue(login(second));
  }

  @Test
  void expiredCodeCannotLogIn() {
    String code = loginCode();
    long remaining = redis.getExpire(loginKey(), TimeUnit.SECONDS);
    assertTrue(remaining > 60 && remaining <= 120);
    // 让真实 Redis 立即执行到期处理，不靠测试线程休眠两分钟。
    assertTrue(redis.expire(loginKey(), Duration.ZERO));
    assertFalse(login(code));
  }

  @Test
  void fifthWrongAttemptInvalidatesTheCode() {
    String code = loginCode();
    // 根据已投递的首位构造必错的六位数字，避免固定样本恰好命中随机码。
    String wrong = (code.startsWith("0") ? "1" : "0") + code.substring(1);
    for (int i = 1; i <= 5; i++) {
      assertFalse(login(wrong));
      assertEquals(i < 5, redis.hasKey(loginKey()));
    }
    assertFalse(login(code));
  }

  @Test
  void simultaneousLoginsConsumeExactlyOnce() throws Exception {
    String code = loginCode();
    // 用屏障让八个真实请求一起提交，排除“先查再删”导致同一码签发多个会话的情况。
    int count = 8;
    CyclicBarrier start = new CyclicBarrier(count);
    List<Future<Boolean>> responses = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(count)) {
      for (int i = 0; i < count; i++) {
        responses.add(
            pool.submit(
                () -> {
                  start.await(5, TimeUnit.SECONDS);
                  return login(code);
                }));
      }
      int winners = 0;
      for (Future<Boolean> response : responses) {
        if (response.get(10, TimeUnit.SECONDS)) {
          winners++;
        }
      }
      assertEquals(1, winners);
      assertFalse(redis.hasKey(loginKey()));
    }
  }

  @Test
  void transportFailureRevokesTheUndeliveredCodeButKeepsCooldown() {
    // 发件失败时也要限制重试频率，避免上游持续故障引起密集重发。
    bindFixture();
    doThrow(new IllegalStateException("模拟邮箱不可达")).when(sender).send(anyString(), anyString());
    assertFalse(send("LOGIN", null).path("success").asBoolean());
    assertFalse(redis.hasKey(loginKey()));
    assertTrue(redis.hasKey("email:cooldown:LOGIN:" + email));
  }

  private boolean bindingStatus(String token) {
    JsonNode response = body(http.get().uri("/user/email/bound").header("Authorization", token));
    assertTrue(response.path("success").asBoolean());
    return response.path("data").asBoolean();
  }

  private String phoneSession(long id) {
    String token = UUID.randomUUID().toString();
    String key = LOGIN_USER_KEY + token;
    keys.add(key);
    redis.opsForHash().put(key, "id", Long.toString(id));
    redis.expire(key, Duration.ofMinutes(5));
    return token;
  }

  private void bindFixture() {
    // 非绑定场景直接准备一条关联，只验证本用例关注的行为，避免依赖其他测试的执行顺序。
    jdbc.update("INSERT INTO tb_user_email(user_id,email) VALUES(1,?)", email);
  }

  private String loginCode() {
    bindFixture();
    return receive("LOGIN", null);
  }

  private String loginKey() {
    return "email:code:LOGIN:" + email;
  }

  private String receive(String purpose, String token) {
    JsonNode response = send(purpose, token);
    assertTrue(response.path("success").asBoolean());
    String code = mailbox.poll();
    assertNotNull(code);
    assertTrue(code.matches("[0-9]{6}"));
    assertFalse(response.toString().contains(code), "接口响应不能泄露验证码");
    return code;
  }

  private JsonNode send(String purpose, String token) {
    // 发件时大写，提交时小写，确认两个入口使用相同的账号规范化规则。
    return post("code", Map.of("email", email.toUpperCase(Locale.ROOT), "purpose", purpose), token);
  }

  private boolean login(String code) {
    return post("login", Map.of("email", email, "code", code), null).path("success").asBoolean();
  }

  private JsonNode post(String path, Map<String, String> form, String token) {
    JsonNode response = body(request(path, form, token));
    if ("login".equals(path) && response.path("success").asBoolean()) {
      keys.add(LOGIN_USER_KEY + response.path("data").asString());
    }
    return response;
  }

  private RestTestClient.RequestHeadersSpec<?> request(
      String path, Map<String, String> form, String token) {
    var spec = http.post().uri("/user/email/" + path).contentType(MediaType.APPLICATION_JSON);
    if (token != null) {
      spec.header("Authorization", token);
    }
    return spec.body(form);
  }

  private JsonNode body(RestTestClient.RequestHeadersSpec<?> request) {
    JsonNode response =
        request.exchange().expectStatus().isOk().returnResult(JsonNode.class).getResponseBody();
    assertNotNull(response);
    assertTrue(response.has("success"));
    return response;
  }
}
