package com.citylens.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.agent.CityLensAgent.Shop;
import com.citylens.dto.UserDTO;
import com.citylens.utils.UserHolder;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CityLensAgentTest {
  private static final Shop SHOP = new Shop("123", "湖边咖啡", "西湖");
  private static final String TOKEN = UUID.randomUUID().toString();
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final AtomicReference<JsonNode> captured = new AtomicReference<>();
  private HttpServer server;
  private CityLensAgent client;

  @BeforeEach
  void setup() throws IOException {
    UserDTO current = new UserDTO();
    current.setId(888L);
    current.setNickName("private-nickname");
    UserHolder.saveUser(current);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    client = new PythonCityLensAgent(server.getAddress().getPort(), TOKEN, 1500);
  }

  @AfterEach
  void close() {
    UserHolder.removeUser();
    server.stop(0);
  }

  private void start(int status, String content) {
    server.createContext(
        "/v1/agent/chat",
        exchange -> {
          try (exchange) {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            captured.set(request);
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            boolean valid = ("Bearer " + TOKEN).equals(auth);
            String reply = content.replace("$id", request.path("requestId").stringValue());
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(valid ? status : 401, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
        });
    server.start();
  }

  @Test
  void springRequiresExplicitOptIn() {
    for (boolean enabled : List.of(false, true)) {
      try (var context = new AnnotationConfigApplicationContext()) {
        context.getEnvironment().getPropertySources().addFirst(
            new MapPropertySource(
                "local",
                Map.of(
                    "citylens.agent.enabled", Boolean.toString(enabled),
                    "citylens.agent.token", TOKEN)));
        context.register(PythonCityLensAgent.class);
        context.refresh();
        assertEquals(enabled ? 1 : 0, context.getBeansOfType(CityLensAgent.class).size());
      }
    }
  }

  @Test
  void requiresServiceCredentialAndCurrentLogin() {
    assertThrows(IllegalArgumentException.class, () -> new PythonCityLensAgent(8765, "", 1000));
    UserHolder.removeUser();
    assertThrows(IllegalStateException.class, () -> client.ask("找店", List.of(SHOP)));
  }

  @Test
  void badInputsAreRejectedBeforeCallingPython() {
    assertThrows(IllegalArgumentException.class, () -> client.ask("  ", List.of()));
    assertThrows(IllegalArgumentException.class, () -> client.ask("好".repeat(1001), List.of()));
    assertThrows(IllegalArgumentException.class, () -> client.ask("找店", List.of(SHOP, SHOP)));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.ask("找店", List.of(new Shop("02", "无效编号", ""))));
  }

  @Test
  void sendsOnlyPublicCandidateFields() {
    start(200, """
        {"requestId":"$id","answer":"试试湖边咖啡","shopIds":["123"]}
        """);
    var reply = client.ask("哪里有咖啡？", List.of(SHOP)).orElseThrow();
    assertEquals("试试湖边咖啡", reply.answer());
    assertEquals(List.of("123"), reply.shopIds());
    assertEquals(3, captured.get().size());
    assertEquals("哪里有咖啡？", captured.get().get("question").stringValue());
    assertEquals(JSON.valueToTree(List.of(SHOP)), captured.get().get("shops"));
    assertThrows(UnsupportedOperationException.class, () -> reply.shopIds().add("1"));
  }

  @Test
  void unexpectedShopCannotBeRecommended() {
    start(200, """
        {"requestId":"$id","answer":"建议","shopIds":["999"]}
        """);
    assertTrue(client.ask("找店", List.of(SHOP)).isEmpty());
  }

  @Test
  void aDifferentRequestCannotSupplyTheAnswer() {
    start(200, """
        {"requestId":"different","answer":"建议","shopIds":[]}
        """);
    assertTrue(client.ask("找店", List.of(SHOP)).isEmpty());
  }

  @Test
  void unexpectedActionFieldFailsClosed() {
    start(200, """
        {"requestId":"$id","answer":"建议","shopIds":[],"action":"order"}
        """);
    assertTrue(client.ask("找店", List.of(SHOP)).isEmpty());
  }

  @Test
  void malformedResponseFallsBack() {
    start(200, "{");
    assertTrue(client.ask("找店", List.of()).isEmpty());
  }

  @Test
  void oversizedResponseFallsBack() {
    start(200, "x".repeat(32769));
    assertTrue(client.ask("找店", List.of()).isEmpty());
  }

  @Test
  void upstreamFailureDoesNotReturnItsBody() {
    start(503, "local error");
    assertTrue(client.ask("找店", List.of()).isEmpty());
  }
}
