package com.citylens.agent.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citylens.agent.client.NoteClient;
import com.citylens.agent.client.NoteClient.Batch;
import com.citylens.agent.client.NoteClient.Candidate;
import com.citylens.agent.client.NoteClient.Shop;
import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.dto.ShopPlan.Filters;
import com.citylens.agent.dto.TurnReply.Grants;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.agent.notes.NoteReview;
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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class VisitPlanTest {
  private static final LocalDate THURSDAY = LocalDate.of(2026, 12, 24);
  private static final String ID = "830101";
  private static final String VERSION = "c".repeat(32);
  private final ShopDiscovery discovery = mock(ShopDiscovery.class);
  private final NoteClient client = mock(NoteClient.class);
  private final NoteReview notes = new NoteReview(client, "i6");
  private final AgentReadTools tools;

  VisitPlanTest() {
    var limits = mock(RateLimiter.class);
    when(limits.allow(anyString(), anyInt(), anyLong())).thenReturn(true);
    tools =
        new AgentReadTools(
            mock(IShopTypeService.class),
            mock(IVoucherOrderService.class),
            limits,
            mock(AgentOrderQuota.class),
            new SimpleMeterRegistry());
    when(discovery.typeId("美食")).thenReturn(1L);
    when(discovery.typeId("咖啡")).thenReturn(5L);
  }

  private static Item shop(String id, String hours) {
    return new Item(id, "样本", "1", null, null, 88L, 46, null, null, null, null, hours);
  }

  private static ShopPlan plan(Map<String, Object> changes) {
    return new ShopPlan("discover", changes, Set.of(), null);
  }

  private ShopConversation.View answer(boolean enabled, Map<String, Object> delta) {
    return answer(enabled, delta, "找店", null);
  }

  private ShopConversation.View answer(
      boolean enabled, Map<String, Object> delta, String message, ShopConversation.View prior) {
    var conversation =
        new ShopConversation(discovery, tools, mock(VoucherTools.class), notes, true, enabled);
    var input = new TurnRequest("t", "", -1, "message", "", message, "", null);
    var receipt =
        new Receipt(
            "execute",
            VERSION,
            "s",
            0,
            "",
            new Grants(false, false),
            "",
            prior == null ? "" : prior.conditions(),
            prior == null ? "" : prior.references());
    return conversation.answer("1", receipt, input, plan(delta));
  }

  @Test
  void dinnerRecommendationsStillUseFoodUnlessCategoryWasExplicitlyCleared() {
    var food =
        VisitPlan.resolve(
            plan(Map.of("scene", "dinner", "recommend", true)), Filters.empty(), true, THURSDAY);
    assertEquals("美食", food.filters().text("category"));
    var all =
        VisitPlan.resolve(
            new ShopPlan("discover", Map.of(), Set.of("category"), null),
            food.filters(),
            true,
            THURSDAY);
    assertNull(
        VisitPlan.resolve(plan(Map.of("maxPrice", 70)), all.filters(), true, THURSDAY)
            .filters()
            .text("category"));
    assertEquals(
        Map.of("scene", "dinner", "recommend", true), VisitPlan.publicFilters(all.filters()));
  }

  @Test
  void eveningChangeCannotInheritAnAfternoonClock() {
    var afternoon = answer(true, Map.of("visitTime", "15:00"));
    for (String when : List.of("今晚", "明晚")) {
      var later =
          answer(
              true,
              Map.of("visitDay", when.equals("今晚") ? "today" : "tomorrow", "scene", "dinner"),
              when + "吃饭",
              afternoon);
      assertEquals("time_scope", later.listing().note());
      assertNull(later.filters().text("visitTime"));
    }
    verifyNoInteractions(discovery, client);
  }

  @Test
  void explicitlyRequestedQuietPeriodCannotBeOverwrittenByAnUnrelatedClock() {
    var afternoon = answer(true, Map.of("visitTime", "15:00"));
    var dinner =
        answer(true, Map.of("preferences.quiet", "required", "scene", "work"), "必须晚餐安静", afternoon);
    assertEquals("time_scope", dinner.listing().note());
    var sameTurn =
        answer(
            true,
            Map.of("visitTime", "15:00", "category", "咖啡", "preferences.quiet", "required"),
            "咖啡店15:00，必须晚餐安静",
            null);
    assertEquals("time_scope", sameTurn.listing().note());
    assertEquals(
        "time_scope", answer(true, Map.of("maxPrice", 80), "人均80以内", sameTurn).listing().note());
    assertFalse(VisitPlan.publicFilters(sameTurn.filters()).containsKey("quietPeriod"));
    verifyNoInteractions(discovery, client);
  }

  @Test
  void dateAndExplicitCategorySurvivePagingWhileInferredDefaultsCanChange() {
    var food =
        VisitPlan.resolve(
            plan(Map.of("scene", "dinner", "visitDay", "tomorrow", "visitTime", "21:00")),
            Filters.empty(),
            true,
            THURSDAY);
    assertEquals("美食", food.filters().text("category"));
    assertEquals("工作日晚餐", food.period("不限时段"));
    assertEquals(THURSDAY.plusDays(1), food.at().toLocalDate());
    assertFalse(VisitPlan.publicFilters(food.filters()).containsKey("sceneCategory"));
    var work =
        VisitPlan.resolve(
            plan(Map.of("scene", "work")), food.filters(), true, THURSDAY.plusDays(1));
    assertEquals(food.at(), work.at());
    assertEquals("咖啡", work.filters().text("category"));
    var group =
        VisitPlan.resolve(
            plan(Map.of("category", "茶饮", "scene", "group")), work.filters(), true, THURSDAY);
    assertEquals("茶饮", group.filters().text("category"));
    assertFalse(group.filters().pending());
    assertFalse(group.socket());
    var chat = VisitPlan.resolve(plan(Map.of("scene", "chat")), group.filters(), true, THURSDAY);
    assertEquals("茶饮", chat.filters().text("category"));
    assertEquals(
        "周末晚餐",
        VisitPlan.resolve(
                plan(Map.of("visitTime", "21:00")), Filters.empty(), true, THURSDAY.plusDays(2))
            .period("不限时段"));
  }

  @Test
  void hoursAreCheckedBeforePagingWithoutInventingAvailability() {
    when(discovery.find(anyLong(), any()))
        .thenReturn(
            new Page(
                List.of(
                    shop("3", "10:00-21:00"),
                    shop("4", null),
                    shop("5", "11:00–23:00"),
                    shop("8", "21:00-01:30")),
                true,
                false,
                false));
    var answer = answer(true, Map.of("scene", "dinner", "visitTime", "21:00"));
    assertEquals("partial", answer.status());
    assertEquals(List.of("5", "8"), answer.listing().ids());
    assertTrue(answer.listing().more());
    assertTrue(answer.text().contains("时段不明"));
    assertTrue(answer.cards().getFirst().hours().contains("按登记时段推算"));
    assertTrue(answer.cards().getFirst().hours().contains("21:00"));
    verifyNoInteractions(client);
  }

  @Test
  void unknownDateAndDisabledScenesNeverAssertOpenOrLoosenFilters() {
    when(discovery.find(anyLong(), any()))
        .thenReturn(new Page(List.of(shop("5", "11:00-23:00")), false, false, false));
    var conditions =
        Map.<String, Object>of(
            "category", "美食", "maxPrice", 100, "visitTime", "21:00", "visitDay", "special");
    var holiday = answer(true, conditions);
    assertEquals("partial", holiday.status());
    assertTrue(holiday.cards().isEmpty());
    assertTrue(holiday.text().contains("未确认"));
    var off = answer(false, conditions);
    assertEquals("partial", off.status());
    assertEquals("美食", off.filters().text("category"));
    assertEquals(100, off.filters().number("maxPrice"));
    assertNull(off.cards().getFirst().hours());
    assertTrue(off.text().contains("未核验"));
    verify(discovery, never()).exists(any());
  }

  @Test
  void noEvidenceForFacilitiesCannotPassAsRequiredOrImplyWifi() {
    when(discovery.find(anyLong(), any()))
        .thenReturn(new Page(List.of(shop("5", "11:00-23:00")), false, false, false));
    var wifi = answer(true, Map.of("scene", "work", "facility", "wifi", "facilityRequired", true));
    assertEquals("clarify", wifi.status());
    assertTrue(wifi.cards().isEmpty());
    when(client.retrieve(anyString(), eq("s6"), eq("i6"), eq("插座"), eq(List.of("5")), anyLong()))
        .thenReturn(new Batch(List.of(new Shop("5", "empty", List.of())), "keyword", false));
    var socket =
        answer(
            true,
            Map.of(
                "scene", "work", "facility", "socket", "facilityRequired", true, "maxPrice", 100));
    assertEquals("partial", socket.status());
    assertTrue(socket.cards().isEmpty());
    verify(discovery, never()).exists(any());
    var soft = answer(true, Map.of("scene", "work", "facility", "wifi"));
    assertEquals(1, soft.cards().size());
    assertTrue(soft.text().contains("无法核实 Wi-Fi"));
  }

  @Test
  void conflictIsShownForSoftAndExcludedForHardUsingOnlyTheRequestedPeriod() {
    var batch =
        new Batch(
            List.of(
                new Shop(
                    ID,
                    "matched",
                    List.of(
                        new Candidate("9007199254740993", "1", 0),
                        new Candidate("9007199254740994", "1", 0),
                        new Candidate("9007199254740995", "1", 0)))),
            "keyword",
            false);
    when(client.retrieve(anyString(), eq("s6"), eq("i6"), anyString(), eq(List.of(ID)), anyLong()))
        .thenReturn(batch);
    for (String strength : List.of("prefer", "required")) {
      var result =
          notes.check(
              new NoteReview.Query(
                  "r",
                  Long.MAX_VALUE,
                  List.of(shop(ID, "10:00-23:00")),
                  Map.of("quiet", strength),
                  "工作日晚餐",
                  null,
                  0,
                  3,
                  null,
                  false,
                  null));
      assertEquals(strength.equals("prefer") ? 1 : 0, result.items().size());
      var proof = result.byShop().get(ID).getFirst();
      assertEquals("conflict", proof.verdict());
      assertEquals(2, proof.citations().size());
      assertTrue(proof.citations().stream().allMatch(c -> c.period().equals("工作日晚餐")));
    }
  }

  @Test
  void unclearRequestsPromptBeforeAnySearch() {
    assertEquals("clarify", answer(true, Map.of("scene", "dinner", "visitDay", "today")).status());
    assertEquals("clarify", answer(true, Map.of("visitTime", "21:00")).status());
    verifyNoInteractions(discovery, client);
  }
}
