package com.citylens.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnReply.Grants;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.orchestration.ShopConversation;
import com.citylens.agent.session.TurnStore.Receipt;
import com.citylens.agent.tools.AgentOrderQuota;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.agent.tools.ShopDiscovery;
import com.citylens.agent.tools.VoucherTools;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IShopTypeService;
import com.citylens.service.IVoucherOrderService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class AgentVoucherReadLimitTest {
  private final RateLimiter limits = mock(RateLimiter.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final AgentReadTools tools =
      new AgentReadTools(
          mock(IShopTypeService.class),
          mock(IVoucherOrderService.class),
          limits,
          new AgentOrderQuota(redis, meters),
          meters);

  private static List<String> keys(String user) {
    return List.of(
        "limit:order-read:" + user, "limit:agent:order-read:" + user, "limit:agent:order:" + user);
  }

  private static RedisScript<Long> script() {
    return any();
  }

  @BeforeEach
  void allowAgentReadWindow() {
    when(limits.allow("agent:public-global", 36, 1000)).thenReturn(true);
  }

  @Test
  void onlyAnUnchargedWindowBoundaryMayBeRetriedOnce() {
    when(redis.execute(script(), eq(keys("7")), eq("2"), eq("1"))).thenReturn(0L, 1L);
    tools.reserveVoucherRead("7");
    verify(redis, times(2)).execute(script(), eq(keys("7")), eq("2"), eq("1"));
    verifyNoMoreInteractions(redis, limits);
  }

  @Test
  void secondBoundaryStillRejectsWithoutAThirdAttempt() {
    when(redis.execute(script(), eq(keys("7")), eq("1"), eq("0"))).thenReturn(0L, 0L, 1L);
    var failure = assertThrows(TurnFailure.class, () -> tools.reserveSharedRead("7"));
    assertEquals(429, failure.status());
    verify(redis, times(2)).execute(script(), eq(keys("7")), eq("1"), eq("0"));
  }

  @Test
  void lostReservationReplyMustNeverBeRetried() {
    when(redis.execute(script(), eq(keys("7")), eq("1"), eq("0")))
        .thenThrow(new IllegalStateException("unknown outcome"));
    assertThrows(IllegalStateException.class, () -> tools.reserveSharedRead("7"));
    verify(redis).execute(script(), eq(keys("7")), eq("1"), eq("0"));
  }

  @Test
  void eachObservedQuotaRejectionStillReturnsTooManyRequests() {
    for (long reason : List.of(0L, 2L, 3L, 4L)) {
      when(redis.execute(script(), eq(keys("7")), eq("2"), eq("1"))).thenReturn(reason);
      var failure = assertThrows(TurnFailure.class, () -> tools.reserveVoucherRead("7"));
      assertEquals(429, failure.status());
    }
    assertEquals(4, meters.getMeters().size());
    var reasons = List.of("window_boundary", "shared_order", "agent_reads", "agent_operations");
    for (var reason : reasons) {
      var counter = meters.get("citylens.agent.limited").tag("reason", reason).counter();
      assertEquals(1, counter.count());
      assertEquals(1, counter.getId().getTags().size());
    }
  }

  @Test
  void agentReadCeilingStopsBeforeTakingTheOriginalSitesRemainingQuota() {
    when(redis.execute(script(), eq(keys("7")), eq("1"), eq("0"))).thenReturn(3L);
    var failure = assertThrows(TurnFailure.class, () -> tools.reserveSharedRead("7"));
    assertEquals(429, failure.status());
    verify(redis).execute(script(), eq(keys("7")), eq("1"), eq("0"));
    verifyNoMoreInteractions(redis, limits);
  }

  @Test
  void onePrivateVoucherTurnReservesBothWalletAndOrderReads() {
    when(redis.execute(script(), eq(keys("7")), eq("2"), eq("1"))).thenReturn(1L);

    tools.reserveVoucherRead("7");

    verify(redis).execute(script(), eq(keys("7")), eq("2"), eq("1"));
    verifyNoMoreInteractions(redis, limits);
  }

  @Test
  void assistantLimitProtectsTheOriginalSitesRemainingQuota() {
    when(redis.execute(script(), eq(keys("7")), eq("2"), eq("1"))).thenReturn(4L);
    var failure = assertThrows(TurnFailure.class, () -> tools.reserveVoucherRead("7"));
    assertEquals(429, failure.status());
    verify(redis).execute(script(), eq(keys("7")), eq("2"), eq("1"));
    verifyNoMoreInteractions(redis, limits);
  }

  @Test
  void exhaustedSharedQuotaStopsAtTheFirstRefusal() {
    when(redis.execute(script(), eq(keys("7")), eq("2"), eq("1"))).thenReturn(2L);
    var failure =
        assertThrows(
            TurnFailure.class, () -> tools.voucherRead("7", () -> "must not run"));
    assertEquals(429, failure.status());
    verify(redis).execute(script(), eq(keys("7")), eq("2"), eq("1"));
    verifyNoMoreInteractions(redis, limits);
  }

  @Test
  void singleOrderLookupStillUsesOnlyOneSharedRead() {
    when(redis.execute(script(), eq(keys("9")), eq("1"), eq("1"))).thenReturn(1L);
    tools.reserveOrderRead("9");
    verify(redis).execute(script(), eq(keys("9")), eq("1"), eq("1"));
    verifyNoMoreInteractions(redis, limits);
  }

  @Test
  void missingOrCorruptQuotaIsNeverTreatedAsAnAvailableRead() {
    when(redis.execute(script(), eq(keys("9")), eq("1"), eq("1"))).thenReturn(-1L).thenReturn(null);
    for (int i = 0; i < 2; i++) {
      var failure = assertThrows(TurnFailure.class, () -> tools.reserveOrderRead("9"));
      assertEquals(503, failure.status());
    }
    verify(redis, times(2)).execute(script(), eq(keys("9")), eq("1"), eq("1"));
    verifyNoMoreInteractions(redis, limits);
  }

  @Test
  void oneRemainingSharedReadCannotStartAPrivateQueryOrItsReplay() {
    var discovery = mock(ShopDiscovery.class);
    var vouchers = mock(VoucherTools.class);
    var shops = new ShopConversation(discovery, tools, vouchers);
    var item = new ShopDiscovery.Item("9", "甲店", "1", null, null, 80L, 45, null, null, null, null);
    when(discovery.typeId("美食")).thenReturn(1L);
    when(discovery.find(eq(7L), any()))
        .thenReturn(new ShopDiscovery.Page(List.of(item), false, false, false));
    when(limits.allow("agent:tool:7", 6, 1000)).thenReturn(true);
    when(limits.allow("agent:tool-global", 48, 1000)).thenReturn(true);
    // 分别模拟新请求和回查时原站都已使用 29 次额度。
    when(redis.execute(script(), eq(keys("7")), eq("2"), eq("1"))).thenReturn(2L);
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

    var request =
        assertThrows(
            TurnFailure.class, () -> shops.answer("7", turn, input, ShopPlan.result("voucher")));
    var replay =
        assertThrows(
            TurnFailure.class, () -> shops.answer("7", turn, null, ShopPlan.result("replay")));
    assertEquals(429, request.status());
    assertEquals(429, replay.status());
    verify(redis, times(2)).execute(script(), eq(keys("7")), eq("2"), eq("1"));
    verifyNoMoreInteractions(redis);
    verifyNoInteractions(vouchers);
  }
}
