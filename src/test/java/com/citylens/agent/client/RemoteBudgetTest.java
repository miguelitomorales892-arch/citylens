package com.citylens.agent.client;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class RemoteBudgetTest {
  @Test
  void downstreamSeesStageCapOrRemainingTimeAndExpiredStagesAreSkipped() throws Exception {
    var calls = new ConcurrentLinkedQueue<Integer>();
    var json = JsonMapper.builder().build();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v2/agent/",
        exchange -> {
          try (exchange) {
            var request = json.readTree(exchange.getRequestBody());
            calls.add(request.path("remainingMs").intValue());
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "application/json");
            headers.set("X-CityLens-Retrieval", "keyword");
            headers.set("X-CityLens-Degraded", "false");
            String response =
                request.has("shopIds")
                    ? """
                      {"requestId":"r","snapshotVersion":"s6","indexVersion":"i6",
                       "shops":[{"shopId":"1","status":"empty","candidates":[]}]}
                      """
                    : """
                      {"requestId":"r","intent":"list_categories","set":{},"clear":[]}
                      """;
            byte[] bytes = response.getBytes(UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
        });
    server.start();
    String host = "http://127.0.0.1:" + server.getAddress().getPort();
    var planner = new CategoryPlanner(host, "test", "6500");
    try (var client = new NoteClient(host, "test")) {
      assertEquals("categories", planner.plan("r", "店铺分类", 7000, false).outcome());
      int plan = calls.remove();
      assertTrue(plan > 0 && plan <= 2500);
      for (int left : List.of(7000, 800)) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(left);
        client.retrieve("r", "s6", "i6", "安静", List.of("1"), deadline);
        int actual = calls.remove();
        assertTrue(actual > 0 && actual <= Math.min(left, 3200));
        if (left == 7000) {
          assertTrue(actual > 2400);
        }
      }
      long expired = System.nanoTime();
      assertEquals("unavailable", planner.plan("r", "店铺分类", 0, false).outcome());
      assertThrows(
          IllegalArgumentException.class,
          () -> client.retrieve("r", "s6", "i6", "安静", List.of("1"), expired));
      assertThrows(
          IllegalArgumentException.class,
          () -> client.evidence("r", "quiet", List.of(), "supported", expired));
      assertTrue(calls.isEmpty());
    } finally {
      planner.shutdown();
      server.stop(0);
    }
  }
}
