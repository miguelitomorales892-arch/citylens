package com.citylens.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnReply.Grants;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.notes.NoteReview;
import com.citylens.agent.orchestration.ShopConversation;
import com.citylens.agent.session.TurnStore.Receipt;
import com.citylens.agent.tools.AgentOrderQuota;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.agent.tools.ShopDiscovery;
import com.citylens.agent.tools.VoucherTools;
import com.citylens.dto.Result;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IShopTypeService;
import com.citylens.service.IVoucherOrderService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AgentReadIsolationTest {
  private final RateLimiter limits = mock(RateLimiter.class);
  private final IVoucherOrderService orders = mock(IVoucherOrderService.class);
  private final AgentOrderQuota quota = mock(AgentOrderQuota.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final AgentReadTools tools =
      new AgentReadTools(mock(IShopTypeService.class), orders, limits, quota, meters);

  AgentReadIsolationTest() {
    when(limits.allow(anyString(), anyInt(), anyLong())).thenReturn(true);
    when(orders.queryMyOrder(1L)).thenReturn(Result.ok());
  }

  @Test
  void remoteNotesCannotOccupyLocalReads() throws Exception {
    var discovery = mock(ShopDiscovery.class);
    var notes = mock(NoteReview.class);
    var shops = new ShopConversation(discovery, tools, mock(VoucherTools.class), notes);
    var item = new ShopDiscovery.Item("9", "甲店", "1", null, null, 80L, 45, null, null, null, null);
    when(discovery.typeId("美食")).thenReturn(1L);
    when(discovery.find(anyLong(), any()))
        .thenReturn(new ShopDiscovery.Page(List.of(item), false, false, false));
    var entered = new CountDownLatch(4);
    var release = new CountDownLatch(1);
    when(notes.check(any()))
        .thenAnswer(
            call -> {
              entered.countDown();
              assertTrue(release.await(5, TimeUnit.SECONDS));
              return null;
            });
    var request = new TurnRequest("c", "s", 1, "message", "", "找美食最好安静", "", null);
    var turn = new Receipt("execute", "r", "s", 1, "", new Grants(false, false), "", "", "");
    var plan =
        new ShopPlan(
            "discover", Map.of("category", "美食", "preferences.quiet", "prefer"), Set.of(), 3);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var calls = new ArrayList<Future<?>>();
      try {
        for (int i = 0; i < 4; i++) {
          calls.add(pool.submit(() -> shops.answer("7", turn, request, plan)));
        }
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        assertEquals("selected", tools.read("8", "selected", "1").outcome());
        assertEquals(42, tools.guarded("9", () -> 42));
      } finally {
        release.countDown();
      }
      for (var call : calls) {
        call.get(3, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  void publicReadsReserveAnOrderSlotAndReleaseAfterFailure() throws Exception {
    var entered = new CountDownLatch(4);
    var release = new java.util.concurrent.CompletableFuture<Boolean>();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        for (int i = 0; i < 4; i++) {
          pool.submit(
              () ->
                  tools.guarded(
                      "7",
                      () -> {
                        entered.countDown();
                        return release.join();
                      }));
        }
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        var busy = assertThrows(TurnFailure.class, () -> tools.guarded("8", () -> 42));
        assertEquals(429, busy.status());
        assertEquals(1, limited("shop_concurrency"));
        assertEquals("selected", tools.read("8", "selected", "1").outcome());
      } finally {
        release.complete(true);
      }
    }
    for (int i = 0; i < 5; i++) {
      assertThrows(IllegalStateException.class, () -> tools.guarded("8", this::failRead));
    }
    assertEquals(42, tools.guarded("8", () -> 42));
  }

  @Test
  void holderAndOrderLookupBlockBothPickerAndVoucherReplayBeforeAnyExtraRead() {
    var discovery = mock(ShopDiscovery.class);
    var vouchers = mock(VoucherTools.class);
    var shops = new ShopConversation(discovery, tools, vouchers);
    var item = new ShopDiscovery.Item("9", "甲店", "1", null, null, 80L, 45, null, null, null, null);
    when(discovery.typeId("美食")).thenReturn(1L);
    when(discovery.find(anyLong(), any()))
        .thenReturn(new ShopDiscovery.Page(List.of(item), false, false, false));
    String filters = "{\"values\":{\"category\":\"美食\"},\"size\":3}";
    String listing =
        """
        {"version":"v","page":1,"ids":["9"],"more":false,"selected":"9",
         "window":{"number":1,"offset":0,"eligible":["9"],"shown":{}},
         "focus":{"mode":"mine"}}
        """;
    var turn =
        new Receipt(
            "completed", "r", "s", 1, "discover", new Grants(false, false), "", filters, listing);
    var input = new TurnRequest("c", "s", 1, "message", "", "第一家我有券吗", "v", null);
    // 两个实际许可都在使用时，第三个请求必须在取数前被拒绝。嵌套调用可避免时序依赖。
    tools.orderRead(
        () ->
            tools.voucherRead(
                "8",
                () -> {
                  assertLimited(() -> tools.read("7", "order_options", ""));
                  assertLimited(() -> shops.answer("7", turn, input, ShopPlan.result("voucher")));
                  assertLimited(() -> shops.answer("7", turn, null, ShopPlan.result("replay")));
                  return true;
                }));
    verifyNoInteractions(vouchers, orders);
    assertEquals(3, limited("order_concurrency"));
    assertThrows(IllegalStateException.class, () -> tools.voucherRead("8", this::failRead));
    assertEquals(42, tools.orderRead(() -> tools.voucherRead("8", () -> 42)));
  }

  private static void assertLimited(org.junit.jupiter.api.function.Executable read) {
    assertEquals(429, assertThrows(TurnFailure.class, read).status());
  }

  @Test
  void failedRemoteAndOrderCallsCannotLeakPermitsOrBypassRateLimits() {
    for (int i = 0; i < 5; i++) {
      assertThrows(
          IllegalStateException.class,
          () ->
              tools.shopRead(
                  "8",
                  release -> {
                    release.run();
                    return failRead();
                  }));
      assertThrows(IllegalStateException.class, () -> tools.orderRead(this::failRead));
    }
    assertEquals(42, tools.guarded("8", () -> 42));
    when(limits.allow("agent:public-global", 36, 1000)).thenReturn(false);
    assertThrows(TurnFailure.class, () -> tools.guarded("8", () -> 42));
    assertEquals("selected", tools.read("8", "selected", "1").outcome());
    when(limits.allow("agent:tool-global", 48, 1000)).thenReturn(false);
    assertThrows(TurnFailure.class, () -> tools.read("8", "selected", "1"));
    assertEquals(1, limited("public_global"));
    assertEquals(1, limited("tool_global"));
  }

  private double limited(String reason) {
    return meters.get("citylens.agent.limited").tag("reason", reason).counter().count();
  }

  private int failRead() {
    throw new IllegalStateException();
  }
}
