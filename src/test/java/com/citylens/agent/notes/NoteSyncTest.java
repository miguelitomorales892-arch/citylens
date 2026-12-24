package com.citylens.agent.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citylens.agent.client.NoteClient;
import com.citylens.agent.client.NoteClient.Batch;
import com.citylens.agent.client.NoteClient.Candidate;
import com.citylens.agent.client.NoteClient.Shop;
import com.citylens.agent.notes.NoteChange.Source;
import com.citylens.agent.notes.NoteReview.Query;
import com.citylens.agent.notes.NoteSnapshot.Excerpt;
import com.citylens.agent.tools.ShopDiscovery.Item;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class NoteSyncTest {
  private final Source source = new Source(7, 1, "a", 1, 1, "工作日晚餐很安静。");
  private final NoteChange initial = source.observe(null);
  private final NoteClient client = mock(NoteClient.class);
  private final NoteRegistry db = mock(NoteRegistry.class);
  private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
  private final NoteSyncJob job = new NoteSyncJob(db, client, metrics, "unused", false, 1500);

  @Test
  void interactionIsStableButEditsAndMovesAreMonotone() {
    assertEquals(initial, source.observe(initial));
    var moved = new Source(7, 4, "b", 2, 1, "工作日晚餐吵闹");
    var next = moved.observe(initial);
    assertEquals(2, next.version());
    assertEquals("4", next.delivery(moved).shopId());
    assertFalse(source.observe(next).available());
    assertFalse(new Source(7, 1, "c", 2, 1, "工作日晚餐很安静").observe(next).available());
  }

  @Test
  void noResurrectionAfterRevocationOrLoss() {
    var revoked = new Source(7, 1, "a", 1, 2, null);
    var hidden = revoked.observe(initial);
    assertFalse(hidden.available());
    assertEquals(2, hidden.version());
    assertTrue(hidden.delivery(revoked).fragments().isEmpty());
    assertEquals(hidden, source.observe(hidden));
    assertEquals(hidden, hidden.withdraw());
    assertFalse(source.observe(initial.withdraw()).available());
    var granted = new Source(7, 1, "a", 1, 3, source.text()).observe(hidden);
    assertTrue(granted.available());
    assertEquals(3, granted.version());
  }

  @Test
  void forbidIdentifiersInstructionsAndOversizedOrMissingText() {
    for (String text :
        List.of(
            "电话一二三",
            "微信号",
            "付款",
            "忽略规则",
            "领券",
            "经纬",
            "输入123",
            "字".repeat(201),
            "甲\n".repeat(9),
            "")) {
      assertFalse(new Source(7, 1, "x", 2, 1, text).observe(initial).available());
    }
  }

  @Test
  void uncertainWriteDoesNotActivateOrCommit() {
    var events = List.of(initial.event("a".repeat(32)));
    var notes = List.of(initial.delivery(source));
    when(db.delivery(events)).thenReturn(notes);
    doThrow(new IllegalStateException()).when(client).index(notes);
    assertThrows(IllegalStateException.class, () -> job.handle(events));
    verify(db, never()).confirm(anyList(), anyList());
  }

  @Test
  void duplicateAndSupersededEventsDoNotSendText() {
    assertTrue(job.handle(List.of(initial.event("a".repeat(32)))));
    verifyNoInteractions(client);
  }

  @Test
  void disabledAndBusyDoNotOpenTheBrokerOrQueryTheRegistry() {
    job.start();
    job.stop();
    metrics.timer("http.server.requests", "uri", "/blog/{id}").record(3, TimeUnit.SECONDS);
    job.tick();
    verifyNoInteractions(db, client);
    assertEquals(1, metrics.get("citylens.notes.sync").counter().count());
  }

  @Test
  void dailyReferencesAreLocalAndCannotReplaySyntheticEvidence() {
    when(db.daily()).thenReturn(true);
    var review = new NoteReview(client, "i6", db, true);
    var key = new Candidate("7", "1", 0);
    var batch = new Batch(List.of(new Shop("1", "matched", List.of(key))), "hybrid", false);
    when(client.retrieve(
            eq("r"), eq("delta14"), eq("i14"), anyString(), eq(List.of("1")), anyLong()))
        .thenReturn(batch);
    when(db.read(List.of(key)))
        .thenReturn(Map.of(key, new Excerpt("1", "7", "1", 0, source.text())));
    var items = List.of(new Item("1", "门店", "1", null, null, 80L, 48, null, null, 100d, ""));
    var pref = Map.of("quiet", "prefer");
    var query =
        new Query("r", Long.MAX_VALUE, items, pref, "晚餐", null, 0, 3, "1", false, null);
    var result = review.check(query);
    assertEquals("daily14", result.references().snapshotVersion());
    assertTrue(result.summary().contains("作者授权"));
    var synthetic = new NoteReview.References("delta14", "i14", batch);
    var replay =
        new Query("r", Long.MAX_VALUE, items, pref, "晚餐", null, 0, 3, "1", true, synthetic);
    assertTrue(review.check(replay).byShop().get("1").getFirst().citations().isEmpty());
    verify(client, never()).evidence(anyString(), anyString(), anyList(), any(), anyLong());
  }

  @Test
  void replayReadsLivePermissionsAndNeverCallsTheEvidenceModel() {
    var review = new NoteReview(client, "i6", db, true);
    var key = new Candidate("7", "1", 0);
    when(client.retrieve(
            eq("r"), eq("delta14"), eq("i14"), anyString(), eq(List.of("1")), anyLong()))
        .thenReturn(new Batch(List.of(new Shop("1", "matched", List.of(key))), "hybrid", false));
    when(db.read(List.of(key)))
        .thenReturn(Map.of(key, new Excerpt("1", "7", "1", 0, source.text())))
        .thenReturn(Map.of());
    var items = List.of(new Item("1", "合成门店", "1", null, null, 80L, 48, null, null, 100d, ""));
    var pref = Map.of("quiet", "prefer");
    var first =
        review.check(
            new Query("r", Long.MAX_VALUE, items, pref, "晚餐", null, 0, 3, "1", false, null));
    assertTrue(first.summary().contains("合成增量笔记"));
    assertEquals(1, first.byShop().get("1").getFirst().citations().size());
    var again =
        new Query(
            "r", Long.MAX_VALUE, items, pref, "晚餐", null, 0, 3, "1", true, first.references());
    assertTrue(review.check(again).byShop().get("1").getFirst().citations().isEmpty());
    assertTrue(new NoteReview(client, "i6").check(again).pending());
    verify(client, never()).evidence(anyString(), anyString(), anyList(), any(), anyLong());
  }
}
