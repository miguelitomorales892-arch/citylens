package com.citylens.analytics;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.mapper.BehaviorMapper;
import com.citylens.service.impl.BehaviorAggregationServiceImpl;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
    properties = {
      "citylens.reliability.scheduling-enabled=false",
      "citylens.analytics.enabled=false"
    })
class BehaviorAggregationIntegrationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired BehaviorAggregationServiceImpl aggregation;
  @Autowired BehaviorMapper mapper;
  @Autowired TransactionTemplate transactions;

  @BeforeEach
  void isolate() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    jdbc.update("DELETE FROM tb_behavior_event");
    jdbc.update("DELETE FROM tb_shop_heat_bucket");
    jdbc.update("DELETE FROM tb_shop_visit_user");
  }

  private static BehaviorEvent event(String id, Long user, String action, long time) {
    return new BehaviorEvent(id, 1, user, action, time);
  }

  @Test
  void scanningDueEventsDoesNotBlockAnotherOrderFromAppendingAnEvent() {
    String first = UUID.randomUUID().toString();
    String next = UUID.randomUUID().toString();
    String insert =
        "INSERT INTO tb_behavior_outbox(event_id,shop_id,payload,next_attempt_at,created_at)"
            + " VALUES(?,1,'{}',?,'2000-01-01')";
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      jdbc.update(insert, first, "2000-01-01");
      transactions.executeWithoutResult(
          tx -> {
            // 保持扫描事务开启，另一连接向到期索引的相邻区间插入，不能等本次认领提交。
            List<String> candidates = mapper.selectClaimableEvents(20);
            assertTrue(candidates.contains(first));
            assertFalse(mapper.lockClaimableEvents(List.of(first)).isEmpty());
            Future<Integer> write =
                workers.submit(() -> jdbc.update(insert, next, "2000-01-02"));
            assertEquals(1, assertDoesNotThrow(() -> write.get(5, TimeUnit.SECONDS)));
          });
    } finally {
      jdbc.update("DELETE FROM tb_behavior_outbox WHERE event_id IN (?,?)", first, next);
    }
  }

  @Test
  void staleClaimAndPreviousOwnerCannotOverwriteALiveLeaseOrCompletedEvent() {
    String id = UUID.randomUUID().toString();
    try {
      jdbc.update(
          "INSERT INTO tb_behavior_outbox(event_id,shop_id,payload,state,lease_owner,lease_until)"
              + " VALUES(?,1,'{}','SENDING','old',TIMESTAMPADD(SECOND,-1,NOW(3)))",
          id);
      List<String> ids = List.of(id);
      assertEquals(1, mapper.claimEvents("new", ids));
      assertTrue(mapper.lockClaimableEvents(ids).isEmpty());
      assertEquals(0, mapper.claimEvents("late", ids));
      assertEquals(0, mapper.renewLease(id, "old"));
      assertEquals(0, mapper.markSent(id, "old"));
      assertEquals(0, mapper.recordSendFailure("PENDING", 1, "late", 1L, id, "old"));
      assertEquals(1, mapper.markSent(id, "new"));
      assertEquals(0, mapper.claimEvents("late", ids));
      jdbc.update(
          "UPDATE tb_behavior_outbox SET state='PENDING',next_attempt_at=TIMESTAMPADD(HOUR,1,NOW())"
              + " WHERE event_id=?",
          id);
      assertEquals(0, mapper.claimEvents("early", ids));
    } finally {
      jdbc.update("DELETE FROM tb_behavior_outbox WHERE event_id=?", id);
    }
  }

  @Test
  void anotherWorkerSkipsClaimedRowsAndCanTakeTheNextBatch() {
    String prefix = UUID.randomUUID().toString();
    List<String> ids = new ArrayList<>();
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 20; i++) {
        String id = prefix + "-" + i;
        ids.add(id);
        mapper.insertOutboxEvent(id, 1L, "{}");
      }
      transactions.executeWithoutResult(
          tx -> {
            List<Map<String, Object>> first = mapper.lockClaimableEvents(ids.subList(0, 10));
            assertEquals(10, first.size());
            var other =
                workers.submit(
                    () ->
                        transactions.execute(
                            task -> {
                              var batch = mapper.lockClaimableEvents(ids);
                              return batch.stream()
                                  .map(row -> (String) row.get("event_id"))
                                  .toList();
                            }));
            var second = assertDoesNotThrow(() -> other.get(5, TimeUnit.SECONDS));
            assertEquals(10, second.size());
            assertTrue(second.containsAll(ids.subList(10, 20)));
          });
      assertEquals(10, mapper.lockClaimableEvents(ids).size());
      assertTrue(mapper.lockClaimableEvents(List.of()).isEmpty());
      assertEquals(0, mapper.claimEvents("empty", List.of()));
    } finally {
      jdbc.update("DELETE FROM tb_behavior_outbox WHERE event_id LIKE ?", prefix + "-%");
    }
  }

  @Test
  void windowUvDeduplicatesAcrossMinutesAndAnonymousVisitsOnlyAddPv() {
    long now = System.currentTimeMillis() / 60000 * 60000;
    aggregation.accept(event("visit-a", 100L, "VISIT", now));
    aggregation.accept(event("visit-b", 100L, "VISIT", now - 60000));
    aggregation.accept(event("visit-c", 101L, "VISIT", now));
    aggregation.accept(event("anonymous", null, "VISIT", now));
    aggregation.accept(event("order", 100L, "ORDER", now));
    aggregation.accept(event("payment", 100L, "PAID", now));
    Map<String, Object> rank = aggregation.ranking(5, 10).get(0);
    assertEquals(4, ((Number) rank.get("pv")).intValue());
    assertEquals(2, ((Number) rank.get("logged_uv")).intValue());
    assertEquals(1, ((Number) rank.get("orders")).intValue());
    assertEquals(1, ((Number) rank.get("mock_payments")).intValue());
    assertEquals(23, ((Number) rank.get("heat")).intValue());
  }

  @Test
  void repeatedAndOutOfOrderDeliveryCannotDoubleCount() throws Exception {
    long now = System.currentTimeMillis();
    BehaviorEvent message = event("same-id", 100L, "VISIT", now);
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      List<Future<?>> results = new ArrayList<>();
      for (int i = 0; i < 18; i++) {
        results.add(pool.submit(() -> aggregation.accept(message)));
      }
      for (Future<?> result : results) {
        result.get(10, TimeUnit.SECONDS);
      }
      aggregation.accept(event("older", 100L, "VISIT", now - 60000));
      aggregation.accept(message);
      assertEquals(
          2L, jdbc.queryForObject("SELECT SUM(visits) FROM tb_shop_heat_bucket", Long.class));
      assertEquals(1, ((Number) aggregation.ranking(5, 10).get(0).get("logged_uv")).intValue());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void oldEventsAreRetainedButExcludedFromCurrentShortWindow() {
    aggregation.accept(event("old", 100L, "VISIT", System.currentTimeMillis() - 10 * 60000));
    assertTrue(aggregation.ranking(5, 10).isEmpty());
    assertEquals(1, aggregation.ranking(60, 10).size());
  }

  @Test
  void conflictingIdentityIsRejectedWithoutChangingCounters() {
    long now = System.currentTimeMillis();
    aggregation.accept(event("conflict", 100L, "VISIT", now));
    assertThrows(
        IllegalArgumentException.class,
        () -> aggregation.accept(event("conflict", 101L, "PAID", now)));
    assertEquals(
        1L, jdbc.queryForObject("SELECT SUM(visits) FROM tb_shop_heat_bucket", Long.class));
    assertEquals(
        0L, jdbc.queryForObject("SELECT SUM(payments) FROM tb_shop_heat_bucket", Long.class));
  }

  @Test
  void validatesSchemaFutureTimestampAndWindowBounds() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            aggregation.accept(
                event("future", 100L, "VISIT", System.currentTimeMillis() + 120000)));
    assertThrows(
        IllegalArgumentException.class,
        () -> aggregation.accept(event("action", 100L, "UNKNOWN", System.currentTimeMillis())));
    assertThrows(IllegalArgumentException.class, () -> aggregation.ranking(30, 10));
  }
}
