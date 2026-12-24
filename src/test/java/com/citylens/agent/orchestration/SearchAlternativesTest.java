package com.citylens.agent.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.ShopPlan.Filters;
import com.citylens.agent.dto.TurnReply.Grants;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.dto.TurnRequest.Location;
import com.citylens.agent.notes.NoteReview;
import com.citylens.agent.session.TurnStore.Receipt;
import com.citylens.agent.tools.AgentOrderQuota;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.agent.tools.ShopDiscovery;
import com.citylens.agent.tools.ShopDiscovery.Page;
import com.citylens.agent.tools.ShopDiscovery.Query;
import com.citylens.agent.tools.VoucherTools;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IShopTypeService;
import com.citylens.service.IVoucherOrderService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SearchAlternativesTest {
  private static final Location POINT = new Location(120.1, 30.2);
  private static final String SOURCE = "a".repeat(32);
  private static final Filters FILTERS =
      new Filters(
          Map.of("category", "美食", "radiusMeters", 1000, "maxPrice", 50, "sort", "price"), 3);
  private final ShopDiscovery discovery = mock(ShopDiscovery.class);
  private final VoucherTools vouchers = mock(VoucherTools.class);
  private final NoteReview notes = mock(NoteReview.class);
  private final RateLimiter limits = mock(RateLimiter.class);
  private final AgentReadTools tools =
      new AgentReadTools(
          mock(IShopTypeService.class),
          mock(IVoucherOrderService.class),
          limits,
          mock(AgentOrderQuota.class),
          new SimpleMeterRegistry());
  private final ShopConversation shops = new ShopConversation(discovery, tools, vouchers, notes);

  SearchAlternativesTest() {
    when(limits.allow(anyString(), anyInt(), anyLong())).thenReturn(true);
    when(discovery.typeId("美食")).thenReturn(1L);
    when(discovery.find(anyLong(), any())).thenReturn(new Page(List.of(), false, false, false));
    when(discovery.exists(any())).thenReturn(true);
  }

  private static long deadline() {
    return System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
  }

  private static TurnRequest input(String message, String source, Location at) {
    return new TurnRequest("t", "s", 3, "message", "", message, source, at);
  }

  private static Receipt previous(ShopConversation.View view) {
    return new Receipt(
        "execute",
        "b".repeat(32),
        "s",
        3,
        "",
        new Grants(true, false),
        "",
        view.conditions(),
        view.references());
  }

  private ShopConversation.View first() {
    var start = new Receipt("execute", SOURCE, "s", 2, "", new Grants(true, false), "", "", "");
    return shops.answer(
        "7",
        start,
        input("找店", "", POINT),
        new ShopPlan("discover", FILTERS.values(), Set.of(), 3));
  }

  @Test
  void emptySearchUsesOnePermitAndTwoIndependentExistenceChecks() {
    var view = first();
    assertEquals("empty", view.status());
    assertEquals(FILTERS, view.filters());
    assertTrue(view.cards().isEmpty());
    assertFalse(view.references().contains("120.1"));
    assertEquals(List.of("radiusMeters", "maxPrice"), view.listing().offered());
    assertEquals(2000, view.reply("t", previous(view)).alternatives().getFirst().value());
    var queries = ArgumentCaptor.forClass(Query.class);
    verify(discovery, times(2)).exists(queries.capture());
    var distance = queries.getAllValues().getFirst();
    var price = queries.getAllValues().getLast();
    assertEquals(2000, distance.radiusMeters());
    assertEquals(50L, distance.maxPrice());
    assertEquals(1000, price.radiusMeters());
    assertEquals(60L, price.maxPrice());
    for (var query : queries.getAllValues()) {
      assertEquals("price", query.sort());
      assertEquals(1L, query.typeId());
      assertEquals(POINT.x(), query.x());
      assertFalse(query.profile());
    }
    verify(limits, times(3)).allow(anyString(), anyInt(), anyLong());
    verifyNoInteractions(vouchers, notes);
  }

  @Test
  void onlyConfirmedOfferChangesOneFieldAndRereads() {
    var turn = previous(first());
    when(discovery.exists(any())).thenReturn(false);
    for (String action : List.of("只提高人均", "只放宽距离")) {
      var view =
          shops.answer(
              "7",
              turn,
              input(action, SOURCE, POINT),
              ShopPlan.result(ShopConversation.command(action)));
      boolean price = action.equals("只提高人均");
      assertEquals(price ? 60 : 50, view.filters().number("maxPrice"));
      assertEquals(price ? 1000 : 2000, view.filters().number("radiusMeters"));
      assertEquals("price", view.filters().text("sort"));
      assertEquals(turn.requestId(), view.listing().version());
      assertNull(view.listing().offered());
    }
    verify(discovery, times(3)).find(anyLong(), any());
  }

  @Test
  void staleConsentMissingPointDisabledAndFabricatedChoiceCannotChangeTheBudget() {
    when(discovery.exists(any())).thenReturn(true, false);
    var turn = previous(first());
    var accept = ShopPlan.result("accept_radius");
    var disabled = new ShopConversation(discovery, tools, vouchers, notes, false, true);
    var valid = input("只放宽距离", SOURCE, POINT);
    for (var view :
        List.of(
            shops.answer("7", turn, valid, ShopPlan.result("accept_price")),
            shops.answer("7", turn, input("只放宽距离", "wrong", POINT), accept),
            shops.answer("7", turn, input("只放宽距离", SOURCE, null), accept),
            disabled.answer("7", turn, valid, accept))) {
      assertEquals("clarify", view.status());
      assertEquals(FILTERS, view.filters());
      assertTrue(view.cards().isEmpty());
    }
    verify(discovery).find(anyLong(), any());
  }

  @Test
  void replayUsesTheSameBoundOptionsWithoutASecondProbe() {
    var initial = first();
    var reply =
        shops.answer("7", previous(initial), input("找店", "", POINT), ShopPlan.result("replay"));
    assertEquals(initial.listing().offered(), reply.listing().offered());
    verify(discovery, times(2)).exists(any());
  }

  @Test
  void laterPagesAndUnstableRowsDoNotProbe() {
    when(discovery.find(anyLong(), any()))
        .thenReturn(
            new Page(List.of(), true, false, false), new Page(List.of(), false, false, true));
    for (int i = 0; i < 2; i++) {
      var view = first();
      assertEquals("partial", view.status());
      assertNull(view.listing().offered());
    }
    verify(discovery, never()).exists(any());
  }

  @Test
  void respectsLocksLimitsTimeoutAndFailure() {
    var seen = new ArrayList<Filters>();
    var locked =
        new Filters(
            Map.of("radiusMeters", 4600, "maxPrice", 50, "lockPrice", true, "lockRadius", true), 3);
    assertTrue(SearchAlternatives.probe(locked, deadline(), seen::add).isEmpty());
    assertTrue(SearchAlternatives.probe(FILTERS, System.nanoTime(), seen::add).isEmpty());
    assertTrue(seen.isEmpty());
    var capped = new Filters(Map.of("radiusMeters", 4600, "maxPrice", 99999), 3);
    assertEquals(List.of("radiusMeters"), SearchAlternatives.probe(capped, deadline(), seen::add));
    assertEquals(5000, seen.getFirst().number("radiusMeters"));
    assertTrue(SearchAlternatives.probe(seen.getFirst(), deadline(), seen::add).isEmpty());
    when(discovery.exists(any())).thenThrow(new IllegalStateException("timeout"));
    var view = first();
    assertEquals("empty", view.status());
    assertEquals(FILTERS, view.filters());
    assertNull(view.listing().offered());
    verify(discovery).exists(any());
  }
}
