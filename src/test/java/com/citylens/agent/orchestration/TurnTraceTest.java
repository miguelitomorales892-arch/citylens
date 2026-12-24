package com.citylens.agent.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.agent.dto.TurnReply;
import com.citylens.agent.notes.NoteReview;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class TurnTraceTest {
  private static final String REQUEST = "a".repeat(32);
  private static final String PRIVATE = "private-778812";

  @Test
  void correlatesOnlyTheServerIdAndAggregatesFallbacksWithoutPayload(CapturedOutput output) {
    var meters = new SimpleMeterRegistry();
    var reply =
        new TurnReply(
            PRIVATE,
            REQUEST,
            PRIVATE,
            2,
            "completed",
            "partial",
            PRIVATE,
            List.of(PRIVATE),
            null,
            Instant.now(),
            Map.of("keyword", PRIVATE),
            PRIVATE,
            1,
            false,
            null,
            null,
            null,
            null,
            new TurnReply.Coverage("page", 8, 8, 8, false),
            null,
            new NoteReview.Coverage("s6", "i6", "2026-12-22", "prefer", 3, 3, 8, "keyword", true),
            null,
            null,
            null);
    TurnTrace.record(meters, reply, "find_shops", 1_000_000);
    assertTrue(output.getAll().contains("request=" + REQUEST));
    assertTrue(output.getAll().contains("tools=shops_vouchers_notes"));
    assertTrue(output.getAll().contains("candidates=8"));
    assertTrue(output.getAll().contains("elapsedMs=1"));
    assertFalse(output.getAll().contains(PRIVATE));
    var timer = meters.get("citylens.agent.turn").tag("reason", "notes_degraded").timer();
    assertEquals(1, timer.count());
    assertFalse(timer.getId().toString().contains(REQUEST));
    assertFalse(timer.getId().toString().contains(PRIVATE));
  }

  @Test
  void rejectsUnexpectedDimensionsAndUntrustedIdentifiers(CapturedOutput output) {
    var meters = new SimpleMeterRegistry();
    var reply =
        new TurnReply(
            PRIVATE, PRIVATE, PRIVATE, 1, PRIVATE, PRIVATE, PRIVATE, null, null, Instant.now());
    TurnTrace.record(meters, reply, PRIVATE, 500);
    assertFalse(output.getAll().contains(PRIVATE));
    assertEquals(1, meters.get("citylens.agent.turn").tag("intent", "other").timer().count());
    assertFalse(meters.getMeters().getFirst().getId().toString().contains(PRIVATE));
  }
}
