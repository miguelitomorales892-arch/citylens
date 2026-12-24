package com.citylens.agent;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.session.GrantRedis;
import com.citylens.agent.session.TurnStore;
import com.citylens.dto.UserDTO;
import com.citylens.utils.RedisConstants;
import com.citylens.utils.UserHolder;
import com.sun.net.httpserver.HttpServer;
import io.lettuce.core.resource.DefaultClientResources;
import io.lettuce.core.resource.NettyCustomizer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 专库中通过真实 MVC 与 Redis 执行，模型接收端用本机 HTTP 记录和阻塞请求。 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citylens.agent.v2.enabled=true",
      "citylens.agent.v2.timeout.ms=4000",
      "citylens.reliability.scheduling-enabled=false",
      "citylens.analytics.enabled=false",
      "citylens.mq.enabled=false"
    })
@Timeout(35)
class AgentTurnIT {
  private static final JsonMapper JSON = new JsonMapper();
  private static final List<JsonNode> CALLS = new CopyOnWriteArrayList<>();
  private static final String KEY = UUID.randomUUID().toString();
  private static final String PUBLIC = "看看有哪些店铺分类";
  private static volatile boolean redirect;
  private static volatile CountDownLatch entered;
  private static volatile CountDownLatch release;
  private static HttpServer planner;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) throws IOException {
    planner = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    planner.createContext(
        "/v2/agent/plan",
        exchange -> {
          try (exchange) {
            if (!("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
              exchange.sendResponseHeaders(401, -1);
              return;
            }
            JsonNode call = JSON.readTree(exchange.getRequestBody());
            CALLS.add(call);
            if (redirect) {
              exchange.getResponseHeaders().set("Location", "/v2/agent/plan");
              exchange.sendResponseHeaders(307, -1);
              return;
            }
            entered.countDown();
            try {
              if (!release.await(6, TimeUnit.SECONDS)) {
                exchange.sendResponseHeaders(503, -1);
                return;
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              return;
            }
            byte[] response =
                JSON.writeValueAsBytes(
                    Map.of(
                        "requestId",
                        call.path("requestId").stringValue(),
                        "intent",
                        "list_categories",
                        "set",
                        Map.of(),
                        "clear",
                        List.of()));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
          }
        });
    planner.start();
    registry.add(
        "citylens.agent.v2.url", () -> "http://127.0.0.1:" + planner.getAddress().getPort());
    registry.add("citylens.agent.token", () -> KEY);
  }

  @AfterAll
  static void stop() {
    if (planner != null) {
      planner.stop(0);
    }
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;

  @Value("${local.server.port}")
  private int port;

  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  private final List<String> loginKeys = new ArrayList<>();
  private String login;
  private long user;

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    entered = new CountDownLatch(1);
    release = new CountDownLatch(0);
    CALLS.clear();
    redirect = false;
    user = ThreadLocalRandom.current().nextLong(700000000, 800000000);
    login = authorize(user);
  }

  private String authorize(long id) {
    String token = UUID.randomUUID().toString().replace("-", "");
    String key = RedisConstants.LOGIN_USER_KEY + token;
    redis.opsForHash().put(key, "id", Long.toString(id));
    redis.expire(key, Duration.ofMinutes(5));
    loginKeys.add(key);
    return token;
  }

  @AfterEach
  void cleanup() {
    release.countDown();
    http.close();
    redis.delete(loginKeys);
  }

  private static String id() {
    return System.currentTimeMillis() + "-" + UUID.randomUUID();
  }

  private static String message(String id, String text) {
    return JSON.writeValueAsString(Map.of("clientTurnId", id, "message", text));
  }

  private static String next(JsonNode data, String id, String field, Object value) {
    return JSON.writeValueAsString(
        Map.of(
            "clientTurnId",
            id,
            field,
            value,
            "sessionId",
            data.get("sessionId").stringValue(),
            "expectedVersion",
            data.get("version").intValue()));
  }

  private CompletableFuture<HttpResponse<String>> call(String token, String data) {
    boolean post = data.startsWith("{");
    URI uri = URI.create("http://127.0.0.1:" + port + "/agent/turns" + (post ? "" : "/" + data));
    HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10));
    if (token != null) {
      request.header("authorization", token);
    }
    if (post) {
      request
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(data));
    }
    return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
  }

  private static JsonNode verify(HttpResponse<String> response, int status) {
    assertEquals(status, response.statusCode());
    assertEquals("private, no-store", response.headers().firstValue("Cache-Control").orElse(""));
    JsonNode body = JSON.readTree(response.body());
    assertEquals(status == 200, body.path("success").booleanValue());
    return body.path("data");
  }

  private JsonNode run(String data, int status) {
    return verify(call(login, data).join(), status);
  }

  @Test
  void eventStreamDoesNotStartWorkOrAcceptQueryCredentials() throws Exception {
    String turn = id();
    String path = "http://127.0.0.1:" + port + "/agent/turns/" + turn + "/events";
    for (String suffix : List.of("", "?x=1")) {
      var request =
          HttpRequest.newBuilder(URI.create(path + suffix))
              .header("Accept", "text/event-stream")
              .header("Authorization", login)
              .timeout(Duration.ofSeconds(3))
              .build();
      var response = http.send(request, HttpResponse.BodyHandlers.ofString());
      verify(response, suffix.isEmpty() ? 404 : 400);
    }
    assertFalse(redis.hasKey("agent:v2:turn:" + turn));
    assertFalse(redis.hasKey("agent:v2:seen:" + turn));
    assertTrue(CALLS.isEmpty());
  }

  @Test
  void onlyThisLoginAndRunningAttemptCanReadProgress() {
    String id = id();
    var input = TurnRequest.parse(message(id, "美食").getBytes(UTF_8));
    var store = new TurnStore(redis, redis, redis, new SimpleMeterRegistry());
    UserDTO buyer = new UserDTO();
    buyer.setId(user);
    UserHolder.saveUser(buyer);
    try {
      var owner = new TurnStore.Login(login);
      var other = new TurnStore.Login(authorize(user));
      var turn = store.begin(owner, input);
      String attempt = turn.requestId();
      assertTrue(store.canStream(owner, id, attempt, false));
      assertFalse(store.canStream(owner, id, "other", false));
      assertFalse(store.canStream(other, id, attempt, false));
      assertFalse(store.canStream(owner, id, attempt, true));
      store.commit(owner, input, attempt, "clarify");
      assertTrue(store.canStream(owner, id, attempt, true));
      assertFalse(store.canStream(owner, id, attempt, false));
      redis.delete(RedisConstants.LOGIN_USER_KEY + login);
      assertFalse(store.canStream(owner, id, attempt, true));
    } finally {
      UserHolder.removeUser();
    }
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void redisFailuresHavePrivateStageSpecificIncidentIds(CapturedOutput output) {
    String turn = id();
    String body =
        JSON.writeValueAsString(
            Map.of("clientTurnId", turn, "action", Map.of("type", "grant", "scope", "location")));
    String counter = "limit:agent:post:" + user;
    String receipt = "agent:v2:turn:" + turn;
    String marker = "private-" + id();
    try {
      redis.opsForValue().set(counter, marker, Duration.ofSeconds(10));
      var throttle = call(login, body).join();
      verify(throttle, 503);
      redis.opsForValue().set(counter, "1", Duration.ofSeconds(10));
      redis.opsForValue().set(receipt, marker, Duration.ofSeconds(10));
      var begin = call(login, body).join();
      var lookup = call(login, turn).join();
      verify(begin, 503);
      verify(lookup, 503);
      var ids = new java.util.HashSet<String>();
      for (var item : Map.of("throttle", throttle, "begin", begin, "lookup", lookup).entrySet()) {
        var response = item.getValue();
        String event = response.headers().firstValue("X-Agent-Incident-Id").orElseThrow();
        assertTrue(event.matches("[0-9a-f]{32}") && ids.add(event));
        String expected = "AgentTurnFailure event=" + event + " stage=" + item.getKey();
        assertTrue(output.getAll().contains(expected + " reason=redis_error status=503"));
        for (String sensitive : List.of(turn, login, marker, "WRONGTYPE", "redis_error")) {
          assertFalse(response.body().contains(sensitive));
        }
      }
      for (String sensitive : List.of(login, turn, marker)) {
        assertFalse(output.getAll().contains(sensitive));
      }
      assertEquals("2", redis.opsForValue().get(counter));
      assertEquals(marker, redis.opsForValue().get(receipt));
      assertTrue(CALLS.isEmpty());
    } finally {
      redis.delete(List.of(counter, receipt));
    }
  }

  /** 只延迟本用例专用客户端的一次真实 Redis 回包，不暂停服务器或阻塞 Netty 事件循环。 */
  private static final class GrantReplyDelay implements NettyCustomizer {
    private final AtomicBoolean armed = new AtomicBoolean();
    private final CountDownLatch delivered = new CountDownLatch(1);

    @Override
    public void afterChannelInitialized(Channel channel) {
      channel
          .pipeline()
          .addFirst(
              new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                  if (!armed.compareAndSet(true, false)) {
                    ctx.fireChannelRead(msg);
                    return;
                  }
                  ctx.executor()
                      .schedule(
                          () -> {
                            ctx.fireChannelRead(msg);
                            delivered.countDown();
                          },
                          1200,
                          TimeUnit.MILLISECONDS);
                }
              });
    }
  }

  @Test
  void slowRedisReplyIsConfirmedOnAnIndependentConnectionBeforeTheDeadline() throws Exception {
    var shared = (LettuceConnectionFactory) redis.getRequiredConnectionFactory();
    var delay = new GrantReplyDelay();
    var resources = DefaultClientResources.builder().nettyCustomizer(delay).build();
    var client = LettuceClientConfiguration.builder().clientResources(resources).build();
    var source = new LettuceConnectionFactory(shared.getStandaloneConfiguration(), client);
    var buyer = new UserDTO();
    buyer.setId(user);
    UserHolder.saveUser(buyer);
    try (var grants = new GrantRedis(source)) {
      var meters = new SimpleMeterRegistry();
      var store = new TurnStore(redis, grants, meters);
      var identity = new TurnStore.Login(login);
      // 预热连接和 EVALSHA，保证被推迟的是授权写入回包，不是握手或 NOSCRIPT。
      var first = new TurnRequest(id(), "", -1, "grant", "location", "", "", null);
      var session = store.begin(identity, first).sessionId();
      var next = new TurnRequest(id(), session, 1, "grant", "profile", "", "", null);
      delay.armed.set(true);
      var confirmed = store.begin(identity, next);
      assertFalse(delay.armed.get());
      assertEquals(1, delay.delivered.getCount());
      assertEquals(1, meters.get("citylens.agent.grant.confirmed").counter().count());
      assertTrue(confirmed.grants().profile());
      assertEquals(2, confirmed.version());
      assertTrue(delay.delivered.await(3, TimeUnit.SECONDS));
      assertEquals("2", redis.opsForHash().get("agent:v2:session:" + session, "version"));
    } finally {
      UserHolder.removeUser();
      resources.shutdown().get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void onlyTheOriginalCompletedGrantMayBeConfirmedAfterItsReplyIsLost() {
    UserDTO buyer = new UserDTO();
    buyer.setId(user);
    UserHolder.saveUser(buyer);
    try {
      for (String event : List.of("unchanged", "logout", "revoke", "clear", "digest", "attempt")) {
        verifyGrantConfirmation(event);
      }
    } finally {
      UserHolder.removeUser();
    }
  }

  private void verifyGrantConfirmation(String event) {
    String token = authorize(user);
    String turn = id();
    var identity = new TurnStore.Login(token);
    var request = new TurnRequest(turn, "", -1, "grant", "location", "", "", null);
    var gate = mock(StringRedisTemplate.class);
    var store = new TurnStore(redis, gate, gate, new SimpleMeterRegistry());
    var calls = new ArrayList<String>();
    String receipt = "agent:v2:turn:" + turn;
    doAnswer(
            call -> {
              RedisScript<String> script = call.getArgument(0);
              List<String> keys = call.getArgument(1);
              Object[] arguments = (Object[]) call.getRawArguments()[2];
              String result = redis.execute(script, keys, arguments);
              calls.add(result);
              if (calls.size() > 1) {
                return result;
              }
              String sid = result.split("\\|")[2];
              if (event.equals("logout")) {
                redis.delete(RedisConstants.LOGIN_USER_KEY + token);
              } else if (event.equals("clear") || event.equals("revoke")) {
                String scope = event.equals("clear") ? "" : "location";
                var change = new TurnRequest(id(), sid, 1, event, scope, "", "", null);
                store.begin(identity, change);
              } else if (!event.equals("unchanged")) {
                redis.opsForHash().put(receipt, event, "changed");
              }
              throw new QueryTimeoutException("simulated lost grant response");
            })
        .when(gate)
        .execute(any(RedisScript.class), anyList(), any(Object[].class));
    if (event.equals("unchanged")) {
      var confirmed = store.begin(identity, request);
      assertTrue(confirmed.grants().location());
      assertEquals(1, confirmed.version());
      assertEquals(calls.getFirst(), calls.getLast());
    } else {
      var denied = assertThrows(TurnFailure.class, () -> store.begin(identity, request));
      assertEquals(event.equals("logout") ? 401 : 409, denied.status());
    }
    assertEquals(2, calls.size());
    assertEquals("1", redis.opsForHash().get(receipt, "version"));
  }

  @Test
  void noStoreIncludesAuthAndInvalidRequests() {
    String turn = id();
    verify(call(null, turn).join(), 401);
    verify(call(null, message(turn, PUBLIC)).join(), 401);
    run(turn, 404);
    run("{\"clientTurnId\":\"" + turn + "\",\"message\":\"x\",\"message\":\"y\"}", 400);
    run("{\"clientTurnId\":\"" + turn + "\",\"message\":\"x\",\"userId\":9}", 400);
    run(message((System.currentTimeMillis() - 360000) + "-" + UUID.randomUUID(), PUBLIC), 409);
    run(message((System.currentTimeMillis() + 60000) + "-" + UUID.randomUUID(), PUBLIC), 409);
    assertTrue(CALLS.isEmpty());
  }

  @Test
  void lostFirstResponseRetrievesFreshCardsWithoutAnotherInference() {
    release = new CountDownLatch(1);
    String turn = id();
    String body = message(turn, PUBLIC);
    CompletableFuture<HttpResponse<String>> pending = call(login, body);
    waitForModel();
    JsonNode progress = run(turn, 200);
    assertEquals("processing", progress.path("executionState").stringValue());
    assertEquals(progress, run(body, 200));
    run(message(turn, "分类"), 409);
    release.countDown();
    JsonNode result = verify(pending.join(), 200);
    assertEquals("ok", result.path("status").stringValue());
    assertEquals(1, result.path("version").intValue());
    assertEquals(progress.path("sessionId"), result.path("sessionId"));
    assertEquals(result.path("sessionId"), run(body, 200).path("sessionId"));
    int count = jdbc.queryForObject("SELECT COUNT(*) FROM tb_shop_type", Integer.class);
    assertEquals(count, result.path("cards").size());
    String title = "核对分类-" + user;
    jdbc.update("INSERT INTO tb_shop_type(name,icon,sort) VALUES(?,'',9000)", title);
    try {
      JsonNode refreshed = run(turn, 200);
      assertEquals(count + 1, refreshed.path("cards").size());
      assertTrue(refreshed.toString().contains(title));
    } finally {
      jdbc.update("DELETE FROM tb_shop_type WHERE name=?", title);
    }
    assertEquals(1, CALLS.size());
    JsonNode call = CALLS.getFirst();
    assertEquals(5, call.size());
    assertEquals(PUBLIC, call.path("question").stringValue());
    assertEquals(result.path("requestId"), call.path("requestId"));
    assertEquals("list_categories", call.at("/allowedIntents/0").stringValue());
    assertTrue(call.path("conditions").isEmpty());
    assertTrue(call.path("remainingMs").intValue() <= 4000);
    assertFalse(call.toString().contains(login));
    String key = "agent:v2:session:" + result.get("sessionId").stringValue();
    assertTrue(redis.getExpire(key) > 1750 && redis.getExpire(key) <= 1800);
    redis.delete(key);
    assertEquals("expired", run(body, 200).path("executionState").stringValue());
    assertEquals("expired", run(turn, 200).path("executionState").stringValue());
    assertEquals(1, CALLS.size());
  }

  private static void waitForModel() {
    try {
      assertTrue(entered.await(4, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  @Test
  void clearCanBeatRegistrationOrInterruptAnInFlightFirstTurn() {
    String id = id();
    run(clearTarget(id), 200);
    assertEquals("expired", run(message(id, PUBLIC), 200).path("executionState").stringValue());
    assertTrue(CALLS.isEmpty());
    release = new CountDownLatch(1);
    String first = id();
    CompletableFuture<HttpResponse<String>> pending = call(login, message(first, PUBLIC));
    waitForModel();
    String clear = clearTarget(first);
    assertEquals("ok", run(clear, 200).path("status").stringValue());
    assertEquals("ok", run(clear, 200).path("status").stringValue());
    release.countDown();
    assertEquals("expired", verify(pending.join(), 200).path("executionState").stringValue());
    assertEquals("expired", run(first, 200).path("executionState").stringValue());
    assertEquals(1, CALLS.size());
  }

  private static String clearTarget(String target) {
    return JSON.writeValueAsString(
        Map.of("clientTurnId", id(), "action", Map.of("type", "clear", "targetTurnId", target)));
  }

  @Test
  void losingTheEarlyClearTombstoneCannotRestartInference() {
    String target = id();
    String clear = clearTarget(target);
    run(clear, 200);
    long ttl = redis.getExpire("agent:v2:seen:" + target);
    assertTrue(ttl > 330 && ttl <= 360);
    assertTrue(redis.delete("agent:v2:turn:" + target));
    run(message(target, PUBLIC), 409);
    run(clearTarget(target), 409);
    assertEquals("ok", run(clear, 200).path("status").stringValue());
    assertFalse(redis.hasKey("agent:v2:turn:" + target));
    assertTrue(CALLS.isEmpty());
  }

  @Test
  void missingRegisteredReceiptCannotMasqueradeAsAnUnseenTarget() {
    String target = id();
    String body = message(target, PUBLIC);
    JsonNode reply = run(body, 200);
    assertTrue(redis.delete("agent:v2:turn:" + target));
    run(clearTarget(target), 409);
    run(body, 409);
    assertFalse(redis.hasKey("agent:v2:turn:" + target));
    run(next(reply, id(), "action", Map.of("type", "clear")), 200);
    assertFalse(redis.hasKey("agent:v2:session:" + reply.get("sessionId").stringValue()));
    assertEquals(1, CALLS.size());
  }

  @Test
  void clearWithKnownSessionFencesAnUnregisteredFollowUpAndItsGrant() {
    JsonNode initial = run(message(id(), "我的订单"), 200);
    String grant = next(initial, id(), "action", Map.of("type", "grant", "scope", "profile"));
    JsonNode granted = run(grant, 200);
    assertTrue(granted.at("/grants/profile").booleanValue());
    String late = next(granted, id(), "message", PUBLIC);
    run(next(granted, id(), "action", Map.of("type", "clear")), 200);
    run(late, 409);
    assertEquals("expired", run(grant, 200).path("executionState").stringValue());
    assertTrue(CALLS.isEmpty());
  }

  @Test
  void concurrentFollowUpsAndRevocationCannotResurrectAnAnswer() {
    JsonNode initial = run(message(id(), "我的订单"), 200);
    String grant = next(initial, id(), "action", Map.of("type", "grant", "scope", "profile"));
    JsonNode granted = run(grant, 200);
    assertTrue(granted.at("/grants/profile").booleanValue());
    assertEquals(2, granted.path("version").intValue());
    release = new CountDownLatch(1);
    String turn = id();
    CompletableFuture<HttpResponse<String>> pending =
        call(login, next(granted, turn, "message", PUBLIC));
    waitForModel();
    run(next(granted, id(), "message", PUBLIC), 409);
    JsonNode revoked =
        run(next(granted, id(), "action", Map.of("type", "revoke", "scope", "profile")), 200);
    assertFalse(revoked.at("/grants/profile").booleanValue());
    assertEquals(3, revoked.path("version").intValue());
    release.countDown();
    assertEquals("expired", verify(pending.join(), 200).path("executionState").stringValue());
    assertEquals("expired", run(grant, 200).path("executionState").stringValue());
    run(next(granted, id(), "message", PUBLIC), 409);
    run(next(revoked, id(), "action", Map.of("type", "clear")), 200);
    assertEquals("expired", run(turn, 200).path("executionState").stringValue());
    assertEquals(1, CALLS.size());
  }

  @Test
  void aNewLoginCannotReadOrReplayAnotherSessionsWork() {
    String turn = id();
    String request = message(turn, PUBLIC);
    JsonNode initial = run(request, 200);
    for (String token : List.of(authorize(user), authorize(user + 1))) {
      verify(call(token, turn).join(), 404);
      verify(call(token, request).join(), 404);
      verify(call(token, next(initial, id(), "message", PUBLIC)).join(), 404);
      verify(call(token, clearTarget(turn)).join(), 404);
    }
    redis.delete(RedisConstants.LOGIN_USER_KEY + login);
    run(turn, 401);
    assertEquals(1, CALLS.size());
  }

  @Test
  void logoutWhileWaitingStopsTheCommit() {
    release = new CountDownLatch(1);
    String turn = id();
    CompletableFuture<HttpResponse<String>> pending = call(login, message(turn, PUBLIC));
    waitForModel();
    redis.delete(RedisConstants.LOGIN_USER_KEY + login);
    release.countDown();
    verify(pending.join(), 401);
    verify(call(authorize(user), turn).join(), 404);
  }

  @Test
  void oldExecutionCannotCommitAfterItsDeadline() {
    release = new CountDownLatch(1);
    String turn = id();
    String body = message(turn, PUBLIC);
    CompletableFuture<HttpResponse<String>> pending = call(login, body);
    waitForModel();
    redis.opsForHash().put("agent:v2:turn:" + turn, "deadline", "0");
    assertEquals("expired", run(turn, 200).path("executionState").stringValue());
    release.countDown();
    assertEquals("expired", verify(pending.join(), 200).path("executionState").stringValue());
    assertEquals("expired", run(body, 200).path("executionState").stringValue());
    redis.delete("agent:v2:turn:" + turn);
    run(body, 409);
    assertEquals(1, CALLS.size());
  }

  @Test
  void privateTextIsNeitherForwardedNorStored() {
    String marker = "PAY_SECRET_77_121.422_31.232";
    String turn = id();
    String question = message(turn, PUBLIC + "，我的订单 " + marker);
    JsonNode reply = run(question, 200);
    assertEquals("clarify", reply.path("status").stringValue());
    for (String key :
        List.of(
            "agent:v2:turn:" + turn, "agent:v2:session:" + reply.get("sessionId").stringValue())) {
      String fields = redis.opsForHash().entries(key).toString();
      assertFalse(fields.contains(login));
      assertFalse(fields.contains(marker));
      assertFalse(fields.contains(PUBLIC));
    }
    assertEquals("refused", run(message(id(), "帮我自动抢券"), 200).path("status").stringValue());
    assertTrue(CALLS.isEmpty());
  }

  @Test
  void pickerProjectsOnlyOwnedTitlesAndRechecksTheOrderOnEveryReplay() {
    long order = 8473263817741029123L;
    String turn = id();
    var action = Map.of("type", "order_options");
    String body = JSON.writeValueAsString(Map.of("clientTurnId", turn, "action", action));
    verify(call(null, body).join(), 401);
    jdbc.update(
        "INSERT INTO tb_voucher_order(id,user_id,voucher_id,title_snapshot) VALUES(?,?,?,?)",
        order, user, order, "测试券");
    try {
      JsonNode first = run(body, 200);
      assertEquals("ok", first.path("status").stringValue());
      JsonNode cards = first.path("cards");
      assertEquals(1, cards.size());
      assertEquals(2, cards.get(0).size());
      assertEquals(String.valueOf(order), cards.get(0).path("order_id").stringValue());
      assertEquals("测试券", cards.get(0).path("title").stringValue());
      run(next(first, id(), "action", action), 400);
      verify(call(authorize(user + 1), turn).join(), 404);
      verify(call(authorize(user), body).join(), 404);
      assertEquals(cards, run(turn, 200).path("cards"));
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=?", order);
      assertEquals(0, run(body, 200).path("cards").size());
      assertEquals("3", redis.opsForValue().get("limit:order-read:" + user));
      redis.opsForValue().set("limit:agent:order:" + user, "3", Duration.ofSeconds(10));
      run(turn, 429);
      assertEquals("3", redis.opsForValue().get("limit:order-read:" + user));
      assertTrue(CALLS.isEmpty());
    } finally {
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=?", order);
    }
  }

  @Test
  void orderSelectionChecksOwnershipAndSharesTheReadBudget() {
    long order = ThreadLocalRandom.current().nextLong(700000000000L, 800000000000L);
    jdbc.update(
        "INSERT INTO tb_voucher_order(id,user_id,voucher_id) VALUES(?,?,?)", order, user, order);
    try {
      Map<String, String> action = Map.of("type", "select_order", "orderId", String.valueOf(order));
      String turn = id();
      String body = JSON.writeValueAsString(Map.of("clientTurnId", turn, "action", action));
      JsonNode reply = run(body, 200);
      assertEquals("ok", reply.path("status").stringValue());
      assertFalse(reply.toString().contains(String.valueOf(order)));
      assertEquals("1", redis.opsForValue().get("limit:order-read:" + user));
      assertEquals("ok", run(turn, 200).path("status").stringValue());
      assertEquals("2", redis.opsForValue().get("limit:order-read:" + user));
      String other = JSON.writeValueAsString(Map.of("clientTurnId", id(), "action", action));
      verify(call(authorize(user + 1), other).join(), 404);
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=?", order);
      run(turn, 404);
      assertTrue(CALLS.isEmpty());
    } finally {
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=?", order);
    }
  }

  @Test
  void crossToolLimitsDoNotExhaustOriginalOrderQuota() {
    redis.opsForValue().set("limit:agent:order:" + user, "3", Duration.ofSeconds(10));
    String target =
        JSON.writeValueAsString(
            Map.of("clientTurnId", id(), "action", Map.of("type", "select_order", "orderId", "1")));
    run(target, 429);
    assertFalse(redis.hasKey("limit:order-read:" + user));
    redis.delete("limit:agent:order:" + user);
    redis.opsForValue().set("limit:order-read:" + user, "30", Duration.ofSeconds(10));
    run(
        JSON.writeValueAsString(
            Map.of("clientTurnId", id(), "action", Map.of("type", "select_order", "orderId", "1"))),
        429);
    assertEquals("30", redis.opsForValue().get("limit:order-read:" + user));
    assertFalse(redis.hasKey("limit:agent:order-read:" + user));
    assertFalse(redis.hasKey("limit:agent:order:" + user));
    assertTrue(CALLS.isEmpty());
  }

  @Test
  void redirectsAreNotFollowedAndOnlyOneRecoveryProbeRuns() throws InterruptedException {
    redirect = true;
    for (int i = 0; i < 4; i++) {
      String post = message(id(), PUBLIC);
      assertEquals("unavailable", run(post, 200).path("status").stringValue());
      assertEquals("unavailable", run(post, 200).path("status").stringValue());
    }
    assertEquals(3, CALLS.size());
    redirect = false;
    Thread.sleep(5100);
    release = new CountDownLatch(1);
    CompletableFuture<HttpResponse<String>> pending = call(login, message(id(), PUBLIC));
    waitForModel();
    assertEquals("unavailable", run(message(id(), PUBLIC), 200).path("status").stringValue());
    release.countDown();
    assertEquals("ok", verify(pending.join(), 200).path("status").stringValue());
    assertEquals(4, CALLS.size());
    assertEquals("ok", run(message(id(), PUBLIC), 200).path("status").stringValue());
    assertEquals(5, CALLS.size());
  }

  @Test
  void admissionIsBoundedBeforeThePlanner() {
    redis.opsForValue().set("limit:agent:post:" + user, "8", Duration.ofSeconds(10));
    redis.opsForValue().set("limit:agent:get:" + user, "12", Duration.ofSeconds(10));
    run(message(id(), PUBLIC), 429);
    run(id(), 429);
    assertTrue(CALLS.isEmpty());
  }
}
