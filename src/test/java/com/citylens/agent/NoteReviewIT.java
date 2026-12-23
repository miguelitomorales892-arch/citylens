package com.citylens.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.citylens.agent.client.NoteClient;
import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.TurnReply.Grants;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.notes.NoteReview;
import com.citylens.agent.orchestration.ShopConversation;
import com.citylens.agent.orchestration.ShopConversation.View;
import com.citylens.agent.session.TurnStore.Receipt;
import com.citylens.agent.tools.AgentOrderQuota;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.agent.tools.ShopDiscovery;
import com.citylens.agent.tools.ShopDiscovery.Item;
import com.citylens.agent.tools.ShopDiscovery.Page;
import com.citylens.agent.tools.VoucherTools;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IShopTypeService;
import com.citylens.service.IVoucherOrderService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Java 实际过 HTTP 走定位和证据两层协议。只监听本机随机端口，不依赖外部模型或业务站点。 */
class NoteReviewIT {
  private final JsonMapper mapper = JsonMapper.builder().build();
  private final List<JsonNode> calls = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private NoteClient client;
  private ShopConversation shops;
  private final VoucherTools vouchers = mock(VoucherTools.class);
  private volatile String fault = "";

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v2/agent/", this::respond);
    server.start();
    client = new NoteClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-only");
    RateLimiter limiter = mock(RateLimiter.class);
    when(limiter.allow(anyString(), anyInt(), anyLong())).thenReturn(true);
    var tools =
        new AgentReadTools(
            mock(IShopTypeService.class),
            mock(IVoucherOrderService.class),
            limiter,
            mock(AgentOrderQuota.class),
            new SimpleMeterRegistry());
    var discovery = mock(ShopDiscovery.class);
    when(discovery.typeId("美食")).thenReturn(1L);
    var items =
        IntStream.rangeClosed(101, 108)
            .mapToObj(
                n ->
                    new Item("830" + n, "合成门店" + n, "1", null, null, 80L, 48, null, null, 100d, ""))
            .toList();
    when(discovery.find(anyLong(), any())).thenReturn(new Page(items, false, false, false));
    shops = new ShopConversation(discovery, tools, vouchers, new NoteReview(client, "i6"));
  }

  @AfterEach
  void stop() {
    client.close();
    server.stop(0);
  }

  private void respond(HttpExchange exchange) throws IOException {
    try (exchange) {
      if (!"Bearer test-only".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
        exchange.sendResponseHeaders(401, -1);
        return;
      }
      var body = mapper.readTree(exchange.getRequestBody());
      calls.add(body);
      String id = body.get("requestId").stringValue();
      Object answer;
      if (exchange.getRequestURI().getPath().equals("/v2/agent/retrieve")) {
        var rows = body.get("shopIds").valueStream().map(n -> row(n.stringValue())).toList();
        answer =
            Map.of(
                "requestId",
                id,
                "snapshotVersion",
                "s6",
                "indexVersion",
                fault.equals("stale") ? "i5" : "i6",
                "shops",
                rows);
        exchange.getResponseHeaders().set("X-CityLens-Retrieval", "keyword");
        exchange.getResponseHeaders().set("X-CityLens-Degraded", "false");
      } else {
        answer =
            Map.of(
                "requestId",
                id,
                "fragmentIds",
                List.of(fault.equals("fabricated") ? "extra" : "f1"),
                "verdict",
                "supported");
      }
      byte[] bytes = mapper.writeValueAsBytes(answer);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, bytes.length);
      exchange.getResponseBody().write(bytes);
    }
  }

  private Map<String, Object> row(String shop) {
    if (fault.equals("partial") && Integer.parseInt(shop) > 830105) {
      return Map.of("shopId", shop, "status", "incomplete", "candidates", List.of());
    }
    String note =
        switch (shop) {
          case "830104" -> "9007199254740997";
          case "830107" -> "9007199254740999";
          default -> null;
        };
    if (note == null) {
      return Map.of("shopId", shop, "status", "empty", "candidates", List.of());
    }
    var hit = Map.of("noteId", note, "version", "1", "segment", 0);
    return Map.of(
        "shopId",
        shop,
        "status",
        "matched",
        "candidates",
        fault.equals("duplicate") ? List.of(hit, hit) : List.of(hit));
  }

  private View ask(View previous, String id, String text, String version, ShopPlan plan) {
    var turn =
        new Receipt(
            "execute",
            id,
            "s",
            2,
            "discover",
            new Grants(false, false),
            "",
            previous == null ? "" : previous.conditions(),
            previous == null ? "" : previous.references());
    var input =
        text == null ? null : new TurnRequest("c", "s", 1, "message", "", text, version, null);
    return shops.answer("789456", turn, input, plan);
  }

  private View first(String feature, String strength) {
    return ask(
        null,
        "one",
        "美食，工作日晚餐安静最重要",
        null,
        new ShopPlan(
            "discover", Map.of("category", "美食", "preferences." + feature, strength), Set.of(), 3));
  }

  @Test
  void roundTripFromRankingThroughSingleStoreAndReplaySendsOnlyApprovedFields() {
    var prior = first("quiet", "priority");
    assertEquals("830104", prior.cards().getFirst().shopId());
    assertEquals(8, prior.notes().checked());
    assertTrue(prior.references().contains("9007199254740997"));
    assertFalse(prior.references().contains("很清静"));
    assertEquals(7, calls.getFirst().size());
    assertEquals("工作日晚餐安静", calls.getFirst().get("query").stringValue());
    var single = ask(prior, "two", "第一家有依据吗", "one", ShopPlan.result("notes"));
    assertEquals("selected", single.notes().scope());
    assertEquals(1, single.notes().checked());
    assertFalse(single.notes().degraded());
    assertEquals(3, calls.size());
    assertEquals(1, calls.get(1).get("shopIds").size());
    var proof = calls.get(2);
    assertEquals(3, proof.size());
    assertEquals("工作日晚餐很清静", proof.get("fragments").get(0).get("text").stringValue());
    assertFalse(proof.toString().contains("830104"));
    assertFalse(calls.toString().contains("789456"));
    var replay = ask(single, "two", null, null, ShopPlan.result("replay"));
    assertEquals(single.cards(), replay.cards());
    assertEquals(3, calls.size());
  }

  @Test
  void pageAndSelectionAreBoundToTheSameAuthorizedListVersion() {
    var prior = first("quiet", "priority");
    var stale = ask(prior, "two", "第一家有依据吗", "old", ShopPlan.result("notes"));
    assertEquals("clarify", stale.status());
    assertEquals(1, calls.size());
    var next = ask(prior, "three", "下一页", "one", ShopPlan.result("next"));
    assertEquals("830103", next.cards().getFirst().shopId());
    var previous = ask(next, "four", "上一页", "three", ShopPlan.result("previous"));
    assertEquals(prior.cards(), previous.cards());
  }

  @Test
  void storefrontOnlyShowsConfirmedRequiredFacilitiesEvenWhenTheIndexTimesOut() {
    var all = first("privateRoom", "required");
    assertEquals(1, all.cards().size());
    assertEquals("830107", all.cards().getFirst().shopId());
    fault = "partial";
    var partial = first("privateRoom", "required");
    assertEquals("partial", partial.status());
    assertTrue(partial.text().contains("5/8"));
    assertTrue(partial.cards().isEmpty());
  }

  @Test
  void incompatibleOrDuplicatedHitsCannotBecomeEvidence() {
    for (String invalid : List.of("stale", "duplicate")) {
      fault = invalid;
      var prior = first("quiet", "priority");
      assertTrue(prior.notes().degraded());
      assertEquals(0, prior.notes().checked());
      assertTrue(prior.cards().getFirst().evidence().getFirst().citations().isEmpty());
    }
    assertEquals(2, calls.size());
  }

  @Test
  void failedEvidenceSelectionRetainsTheVerifiedOriginalWithoutRetry() {
    var prior = first("quiet", "priority");
    fault = "fabricated";
    var fallback = ask(prior, "two", "第一家有依据吗", "one", ShopPlan.result("notes"));
    assertEquals("partial", fallback.status());
    assertTrue(fallback.notes().degraded());
    assertEquals(
        "工作日晚餐很清静",
        fallback.cards().getFirst().evidence().getFirst().citations().getFirst().text());
    assertEquals(3, calls.size());
  }

  @Test
  void failedRetrievalDoesNotInvalidatePreviouslyConfirmedVouchers() {
    var offer =
        new VoucherTools.Offer(
            "1",
            "830104",
            "合成券",
            "",
            "ordinary",
            100L,
            200L,
            "open",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    when(vouchers.batch(anyString(), any(), any(), (Long) org.mockito.ArgumentMatchers.isNull()))
        .thenReturn(new VoucherTools.Batch(Map.of(830104L, List.of(offer)), false));
    fault = "stale";
    var response =
        ask(
            null,
            "one",
            "美食，必须有券，最好安静",
            null,
            new ShopPlan(
                "discover",
                Map.of("category", "美食", "preferences.quiet", "prefer", "voucherNeed", "listed"),
                Set.of(),
                3));
    assertEquals("partial", response.status());
    assertEquals(1, response.notes().planned());
    assertEquals(1, response.cards().size());
    assertEquals("830104", response.cards().getFirst().shopId());
    assertTrue(response.text().contains("已按在售券筛选"));
    assertFalse(response.text().contains("部分券条件无法核实"));
  }
}
