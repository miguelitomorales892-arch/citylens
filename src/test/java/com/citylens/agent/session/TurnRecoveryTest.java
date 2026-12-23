package com.citylens.agent.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnRequest;
import com.citylens.dto.UserDTO;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class TurnRecoveryTest {
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final TurnStore store = new TurnStore(redis, redis, redis, meters);
  private final List<String> calls = new ArrayList<>();
  private final TurnRequest grant =
      new TurnRequest("test-turn", "", -1, "grant", "location", "", "", null);
  private TurnStore.Login login;

  @BeforeEach
  void setup() {
    UserDTO buyer = new UserDTO();
    buyer.setId(17L);
    UserHolder.saveUser(buyer);
    login = new TurnStore.Login("private-token");
  }

  @AfterEach
  void cleanup() {
    UserHolder.removeUser();
  }

  private void failFirst(RuntimeException failure, String response) {
    doAnswer(
            call -> {
              RedisScript<?> script = call.getArgument(0);
              calls.add(script.getScriptAsString());
              if (response == null || calls.size() == 1) {
                throw failure;
              }
              return response;
            })
        .when(redis)
        .execute(any(RedisScript.class), anyList(), any(Object[].class));
  }

  @Test
  void lostGrantReplyUsesOneReadOnlyConfirmation() {
    failFirst(new QueryTimeoutException("private"), "completed|r|s|1|grant|1|0|||");
    assertTrue(store.begin(login, grant).grants().location());
    assertEquals(1, meters.get("citylens.agent.grant.confirmed").counter().count());
    assertEquals(2, calls.size());
    assertTrue(calls.get(0).contains("HSET"));
    assertTrue(calls.get(1).contains("HMGET"));
    assertTrue(
        calls.get(1).lines()
            .filter(line -> line.contains("redis.call"))
            .allMatch(line -> line.matches(".*redis.call\\('(HMGET|HGET|TIME)'.*")));
  }

  @Test
  void confirmationWhichArrivesAfterTheGrantDeadlineIsNotAccepted() {
    doAnswer(
            call -> {
              RedisScript<?> script = call.getArgument(0);
              calls.add(script.getScriptAsString());
              if (calls.size() == 1) {
                throw new QueryTimeoutException("delayed response");
              }
              Thread.sleep(850);
              return "completed|r|s|1|grant|1|0|||";
            })
        .when(redis)
        .execute(any(RedisScript.class), anyList(), any(Object[].class));
    var failure = assertThrows(TurnFailure.class, () -> store.begin(login, grant));
    assertEquals(503, failure.status());
    assertEquals(TurnFailure.Stage.CONFIRM, failure.stage());
    assertEquals(2, calls.size());
  }

  @Test
  void missingConfirmationOrAnotherTimeoutFailsClosed() {
    failFirst(new QueryTimeoutException("private"), "503");
    var failure = assertThrows(TurnFailure.class, () -> store.begin(login, grant));
    assertEquals(503, failure.status());
    assertEquals("redis_timeout", failure.reason());
    assertEquals(TurnFailure.Stage.CONFIRM, failure.stage());
    assertTrue(failure.getCause() == null && !failure.getMessage().contains("private"));
    assertEquals(2, calls.size());
    calls.clear();
    failFirst(new QueryTimeoutException("private"), null);
    assertEquals(503, assertThrows(TurnFailure.class, () -> store.begin(login, grant)).status());
    assertEquals(2, calls.size());
  }

  @Test
  void interruptionSkipsTheProbeAndRetainsTheSignal() {
    failFirst(new QueryTimeoutException("private"), null);
    Thread.currentThread().interrupt();
    try {
      var failure = assertThrows(TurnFailure.class, () -> store.begin(login, grant));
      assertEquals(TurnFailure.Stage.BEGIN, failure.stage());
      assertEquals("redis_timeout", failure.reason());
      assertTrue(Thread.currentThread().isInterrupted());
      assertEquals(1, calls.size());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void noRetryForOtherOperationsOrConnectionLoss() {
    failFirst(new QueryTimeoutException("private"), null);
    for (String op : List.of("message", "revoke", "clear", "order_options")) {
      var input = new TurnRequest("t", "", -1, op, "", "", "", null);
      assertEquals(503, assertThrows(TurnFailure.class, () -> store.begin(login, input)).status());
    }
    assertEquals(503, assertThrows(TurnFailure.class, () -> store.lookup(login, "t")).status());
    assertThrows(TurnFailure.class, () -> store.commit(login, grant, "r", "discover"));
    failFirst(new RedisConnectionFailureException("private"), null);
    assertEquals(503, assertThrows(TurnFailure.class, () -> store.begin(login, grant)).status());
    assertEquals(7, calls.size());
  }
}
