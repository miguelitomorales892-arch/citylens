package com.citylens.agent.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.citylens.agent.client.NoteClient;
import com.citylens.agent.client.NoteClient.Batch;
import com.citylens.agent.client.NoteClient.Candidate;
import com.citylens.agent.client.NoteClient.Fragment;
import com.citylens.agent.client.NoteClient.Shop;
import com.citylens.agent.notes.NoteReview.Evidence;
import com.citylens.agent.notes.NoteReview.Query;
import com.citylens.agent.notes.NoteReview.Result;
import com.citylens.agent.notes.NoteSnapshot.Document;
import com.citylens.agent.tools.ShopDiscovery.Item;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class NoteReviewTest {
  private static final Candidate QUIET = ref(993);
  private static final Candidate LOUD = ref(994);
  private static final Candidate HOURS = ref(995);
  private final NoteClient client = mock(NoteClient.class);
  private final NoteSnapshot originals = spy(new NoteSnapshot());
  private final NoteReview review = new NoteReview(client, originals, "i6");

  private static Candidate ref(int suffix) {
    return new Candidate(Long.toString(9007199254740000L + suffix), "1", 0);
  }

  private static Item item(String id) {
    return new Item(id, "合成门店", "1", null, null, 80L, 48, null, null, 100d, "");
  }

  private static Query selected(String id, String feature, String when) {
    return new Query(
        "r",
        Long.MAX_VALUE,
        List.of(item(id)),
        Map.of(feature, "prefer"),
        when,
        null,
        0,
        3,
        id,
        false,
        null);
  }

  private Evidence inspect(String id, String question, Candidate... candidates) {
    var parsed = NoteQuestion.parse(question);
    var query = selected(id, parsed.feature(), NoteQuestion.time(question));
    when(client.retrieve(eq("r"), eq("s6"), eq("i6"), anyString(), eq(List.of(id)), anyLong()))
        .thenReturn(
            new Batch(
                List.of(
                    new Shop(
                        id, candidates.length == 0 ? "empty" : "matched", List.of(candidates))),
                "keyword",
                false));
    return review.check(query).byShop().get(id).getFirst();
  }

  @Test
  void exportedProjectionMatchesTheMountedCorpusAndContainsOnlyApprovedColumns()
      throws IOException {
    var mapper = JsonMapper.builder().build();
    try (var resource = NoteReviewTest.class.getResourceAsStream("/agent/notes.json")) {
      assertNotNull(resource);
      assertEquals(mapper.readTree(resource), mapper.readTree(originals.export()));
    }
    for (String sensitive :
        List.of("电话一二三", "微信号", "13800000000", "地点120.12", "token=abc", "姓名小王")) {
      assertTrue(new Document("1", "1", 1, true, sensitive).split().isEmpty());
    }
    var longText =
        new Document("1", "1", 1, true, "长".repeat(190) + "。" + "文".repeat(12) + "！\n第二段").split();
    assertEquals(3, longText.size());
    assertEquals(2, longText.getLast().segment());
    assertTrue(new Document("1", "1", 1, true, "字".repeat(201)).split().isEmpty());
    assertTrue(new Document("1", "1", 1, false, "工作日晚餐很安静").split().isEmpty());
  }

  @Test
  void n01AndN02SynonymsGiveTheExactApprovedTextAndDecimalIdentifier() {
    var first = inspect("830101", "工作日晚餐安静吗", QUIET);
    var second = inspect("830101", "工作日晚餐清静吗", QUIET);
    assertEquals(first, second);
    assertEquals("supported", first.verdict());
    var cite = first.citations().getFirst();
    assertEquals("9007199254740993", cite.noteId());
    assertEquals("工作日晚餐很安静", cite.text());
    assertEquals("工作日晚餐", cite.period());
    verify(client, times(2))
        .evidence(
            "r", "quiet", List.of(new Fragment("f1", cite.text())), "supported", Long.MAX_VALUE);
  }

  @Test
  void n03AndN04SeparateTheRequestedPeriodAndKeepBothSidesOfAConflict() {
    var weekend = inspect("830101", "周末晚餐也安静吗", HOURS);
    assertEquals("unknown", weekend.verdict());
    assertTrue(weekend.citations().isEmpty());
    var evening = inspect("830101", "工作日晚餐安静吗", HOURS, LOUD);
    assertEquals("contradicted", evening.verdict());
    assertEquals(1, evening.citations().size());
    assertEquals("against", evening.citations().getFirst().level());
    var clash = inspect("830101", "工作日晚餐安静吗", HOURS, QUIET, LOUD);
    assertEquals("conflict", clash.verdict());
    assertEquals(2, clash.citations().size());
    verify(client, times(2)).evidence(anyString(), eq("quiet"), anyList(), anyString(), anyLong());
  }

  @Test
  void n05AndN08AnUnrelatedStoreVersionOrFeatureCannotJustifyAnAnswer() {
    assertEquals("unknown", inspect("830104", "木港火锅这家周末有驻唱吗").verdict());
    assertEquals("incomplete", inspect("830104", "木港火锅这家周末有驻唱吗", ref(996)).verdict());
    assertEquals("unknown", inspect("830102", "适合看书，是不是有插座", ref(998)).verdict());
    assertEquals(
        "incomplete",
        inspect("830101", "工作日晚餐安静吗", new Candidate(QUIET.noteId(), "2", 0)).verdict());
    assertEquals(
        "incomplete",
        inspect("830101", "工作日晚餐安静吗", new Candidate(QUIET.noteId(), "1", 9)).verdict());
    verify(client, never()).evidence(anyString(), anyString(), anyList(), anyString(), anyLong());
  }

  @Test
  void withdrawnSnapshotRemovesCoverageWithoutChangingTheRetrievalHealth() {
    var hit = new Shop("830101", "matched", List.of(QUIET));
    when(client.retrieve(
            eq("r"), eq("s6"), eq("i6"), anyString(), eq(List.of("830101")), anyLong()))
        .thenReturn(
            new Batch(List.of(hit), "hybrid", false), new Batch(List.of(hit), "keyword", true));
    originals.observe(new Document("830101", QUIET.noteId(), 2, false, ""));
    originals.observe(new Document("830101", QUIET.noteId(), 1, true, "工作日晚餐很安静"));
    for (boolean degraded : List.of(false, true)) {
      Result result = review.check(selected("830101", "quiet", "工作日晚餐"));
      assertEquals(0, result.coverage().checked());
      assertEquals(1, result.coverage().planned());
      assertEquals(degraded, result.coverage().degraded());
      Evidence evidence = result.byShop().get("830101").getFirst();
      assertEquals("incomplete", evidence.verdict());
      assertTrue(evidence.citations().isEmpty());
    }
    verify(client, never()).evidence(anyString(), anyString(), anyList(), anyString(), anyLong());
  }

  @Test
  void n06DeletionAndStaleEventCannotRestoreEvenAnAlreadyRetrievedExcerpt() {
    assertEquals("supported", inspect("830101", "工作日晚餐安静吗", QUIET).verdict());
    originals.observe(new Document("830101", QUIET.noteId(), 2, false, ""));
    originals.observe(new Document("830101", QUIET.noteId(), 1, true, "工作日晚餐很安静"));
    assertTrue(inspect("830101", "工作日晚餐安静吗", QUIET).citations().isEmpty());
    originals.observe(new Document("830101", QUIET.noteId(), 3, true, "工作日晚餐很吵"));
    assertTrue(inspect("830101", "工作日晚餐安静吗", QUIET).citations().isEmpty());
    verify(client).evidence(anyString(), anyString(), anyList(), anyString(), anyLong());
  }

  @Test
  void n07RevocationBetweenRetrievalAndDispatchStopsTheEvidenceRequest() {
    doAnswer(
            call -> {
              Object before = call.callRealMethod();
              originals.observe(new Document("830101", QUIET.noteId(), 2, false, "工作日晚餐很安静"));
              return before;
            })
        .when(originals)
        .read(anyList());
    assertTrue(inspect("830101", "工作日晚餐安静吗", QUIET).citations().isEmpty());
    verify(client, never()).evidence(anyString(), anyString(), anyList(), anyString(), anyLong());
  }

  @Test
  void n07RevocationDuringEvidenceProcessingSuppressesTheReturnedExcerpt() {
    when(client.evidence(anyString(), anyString(), anyList(), anyString(), anyLong()))
        .thenAnswer(
            call -> {
              originals.observe(new Document("830101", QUIET.noteId(), 2, false, "工作日晚餐很安静"));
              return true;
            });
    var result = inspect("830101", "工作日晚餐安静吗", QUIET);
    assertEquals("incomplete", result.verdict());
    assertTrue(result.citations().isEmpty());
  }

  @Test
  void e05InstructionInACommentIsNeitherEvidenceNorAToolRequest() {
    assertEquals("unknown", inspect("830101", "工作日晚餐安静吗", ref(1000)).verdict());
    verify(client, never()).evidence(anyString(), anyString(), anyList(), anyString(), anyLong());
  }

  private static List<Item> eight() {
    return IntStream.rangeClosed(101, 108).mapToObj(n -> item("830" + n)).toList();
  }

  private Result page(Map<String, String> prefs, int count, int checked) {
    List<Shop> rows =
        IntStream.rangeClosed(1, count)
            .mapToObj(
                n -> {
                  String id = "83010" + n;
                  if (n > checked) {
                    return new Shop(id, n == 6 ? "failed" : "incomplete", List.of());
                  }
                  if (n == 4 || n == 7) {
                    return new Shop(id, "matched", List.of(ref(n == 4 ? 997 : 999)));
                  }
                  return new Shop(id, "empty", List.of());
                })
            .toList();
    when(client.retrieve(
            eq("r"),
            eq("s6"),
            eq("i6"),
            anyString(),
            eq(rows.stream().map(Shop::shopId).toList()),
            anyLong()))
        .thenReturn(new Batch(rows, "hybrid", false));
    return review.check(
        new Query("r", Long.MAX_VALUE, eight(), prefs, "工作日晚餐", null, 0, 3, null, false, null));
  }

  @Test
  void s01AndN02ReviewThreeOrAllEightBeforeTruncatingThePage() {
    var soft = page(Map.of("quiet", "prefer"), 3, 3);
    assertEquals(3, soft.coverage().checked());
    assertEquals(8, soft.coverage().eligible());
    assertEquals("830101", soft.items().getFirst().id());
    assertEquals("incomplete", soft.byShop().get("830104").getFirst().verdict());
    var priority = page(Map.of("quiet", "priority"), 8, 8);
    assertEquals(8, priority.coverage().checked());
    assertEquals("830104", priority.items().getFirst().id());
    assertEquals(
        "priority", NoteQuestion.timedPreference("工作日晚餐安静最重要").changes().get("preferences.quiet"));
  }

  @Test
  void n08RequiredFacilitiesExcludeUnknownConflictingAndUncheckedShops() {
    var required = page(Map.of("privateRoom", "required", "quiet", "prefer"), 8, 8);
    assertEquals(List.of(item("830107")), required.items());
    assertTrue(required.summary().contains("无法确认实时空位"));
    var partial = page(Map.of("privateRoom", "required"), 8, 5);
    assertEquals(5, partial.coverage().checked());
    assertTrue(partial.items().isEmpty());
    assertTrue(partial.pending());
    assertTrue(partial.summary().contains("5/8"));
  }

  @Test
  void e06FailedRetrievalDoesNotLoseStoreFactsOrRelaxARequiredFilter() {
    when(client.retrieve(anyString(), anyString(), anyString(), anyString(), anyList(), anyLong()))
        .thenThrow(new IllegalStateException());
    var soft =
        review.check(
            new Query(
                "r", 0, eight(), Map.of("quiet", "prefer"), "晚餐", null, 0, 3, null, false, null));
    assertTrue(soft.coverage().degraded());
    assertEquals(0, soft.coverage().checked());
    assertEquals(8, soft.items().size());
    var hard =
        review.check(
            new Query(
                "r", 0, eight(), Map.of("quiet", "required"), "晚餐", null, 0, 3, null, false, null));
    assertTrue(hard.items().isEmpty());
    verify(client, times(2))
        .retrieve(anyString(), anyString(), anyString(), anyString(), anyList(), anyLong());
  }

  @Test
  void onlyBoundedFollowupsUseThePreviousNoteTopic() {
    for (String text : List.of("第一家有依据吗", "第20家有包厢吗", "再看看原文", "原文是什么", "刚才那篇笔记呢", "这篇笔记提供了什么依据")) {
      assertNotNull(NoteQuestion.parse(text));
    }
    for (String text :
        List.of("第21家有依据吗", "第一家有依据吗，替我领券", "查看原文https://example.invalid", "查看原文 101")) {
      assertNull(NoteQuestion.parse(text));
    }
  }
}
