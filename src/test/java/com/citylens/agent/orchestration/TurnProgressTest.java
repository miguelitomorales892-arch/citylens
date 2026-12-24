package com.citylens.agent.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.orchestration.TurnProgress.Event;
import com.citylens.agent.orchestration.TurnProgress.Stage;
import com.citylens.agent.session.TurnStore;
import com.citylens.agent.session.TurnStore.Login;
import com.citylens.dto.UserDTO;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class TurnProgressTest {
  private final TurnStore store = mock(TurnStore.class);
  private final AtomicBoolean authorized = new AtomicBoolean(true);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final LinkedBlockingQueue<Event> sent = new LinkedBlockingQueue<>();
  private final CountDownLatch writing = new CountDownLatch(1);
  private final CountDownLatch unblock = new CountDownLatch(1);
  private volatile boolean slow;
  private volatile boolean fail;
  private final TurnProgress events = new TurnProgress(store, meters, true, Probe::new);

  class Probe extends SseEmitter {
    Probe(long deadline) {
      super(deadline);
    }

    @Override
    public void send(SseEventBuilder message) throws IOException {
      if (slow) {
        writing.countDown();
        try {
          if (!unblock.await(2, TimeUnit.SECONDS)) {
            throw new IOException();
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IOException();
        }
      }
      if (fail) {
        throw new IOException();
      }
      for (var part : message.build()) {
        if (part.getData() instanceof Event event) {
          sent.add(event);
        }
      }
    }
  }

  private Login login(int user) {
    UserDTO dto = new UserDTO();
    dto.setId((long) user);
    UserHolder.saveUser(dto);
    try {
      return new Login("session-" + user);
    } finally {
      UserHolder.removeUser();
    }
  }

  @BeforeEach
  void setup() {
    when(store.canStream(any(), anyString(), anyString(), anyBoolean()))
        .thenAnswer(call -> authorized.get());
  }

  @AfterEach
  void shutdown() {
    unblock.countDown();
    events.shutdown();
  }

  private TurnProgress.Flight start(String id) {
    var flight = events.start(id, "attempt", "session", 2, System.nanoTime());
    flight.publish(Stage.PLANNING, null);
    return flight;
  }

  private void rejected(int status, int user, String id) {
    var problem = assertThrows(TurnFailure.class, () -> events.subscribe(login(user), id));
    assertEquals(status, problem.status());
  }

  private void released() throws InterruptedException {
    for (int i = 0; i < 100 && events.active() != 0; i++) {
      Thread.sleep(10);
    }
    assertEquals(0, events.active());
  }

  @Test
  void separateUserAndJvmLimitsAreReleasedWhenTurnsEnd() throws Exception {
    for (int i = 1; i <= 5; i++) {
      start("id" + i);
    }
    for (int i = 1; i <= 4; i++) {
      events.subscribe(login(i), "id" + i);
      if (i == 1) {
        rejected(429, 1, "id5");
      }
    }
    rejected(429, 5, "id5");
    assertEquals(4, events.active());
    events.invalidate("session", 2);
    assertEquals(4, events.active());
    events.invalidate("session", 3);
    released();
    rejected(404, 5, "id5");
  }

  @Test
  void missingUnauthorizedExpiredAndDisabledCannotStartWork() {
    rejected(404, 1, "unknown");
    events.start("expired", "a", "s", 0, System.nanoTime() - TimeUnit.SECONDS.toNanos(9));
    rejected(404, 1, "expired");
    start("registered");
    authorized.set(false);
    rejected(404, 2, "registered");
    assertEquals(0, events.active());
    var disabled = new TurnProgress(store, new SimpleMeterRegistry(), false, Probe::new);
    try {
      assertNull(disabled.subscribe(login(1), "registered"));
      assertEquals(0, disabled.active());
    } finally {
      disabled.shutdown();
    }
  }

  @Test
  void slowReaderGetsOnlyLatestStageThenTerminalWithoutBlockingPost() throws Exception {
    slow = true;
    var flight = start("slow");
    events.subscribe(login(1), "slow");
    assertTrue(writing.await(1, TimeUnit.SECONDS));
    flight.publish(Stage.SEARCHING, null);
    flight.publish(Stage.CANDIDATES, 8);
    flight.publish(Stage.CHECKING_NOTES, 7);
    unblock.countDown();
    assertEquals(new Event("slow", 1, Stage.PLANNING, null), sent.poll(1, TimeUnit.SECONDS));
    assertEquals(new Event("slow", 4, Stage.CHECKING_NOTES, 7), sent.poll(1, TimeUnit.SECONDS));
    flight.finish(Stage.DEGRADED);
    assertEquals(new Event("slow", 5, Stage.DEGRADED, null), sent.poll(1, TimeUnit.SECONDS));
    released();
    rejected(404, 1, "slow");
  }

  @Test
  void checksPermissionBeforeEachSendAndStopsOnRevocation() throws Exception {
    var flight = start("revoked");
    events.subscribe(login(1), "revoked");
    assertEquals(Stage.PLANNING, sent.poll(1, TimeUnit.SECONDS).stage());
    authorized.set(false);
    flight.publish(Stage.CANDIDATES, 3);
    released();
    assertTrue(sent.isEmpty());
  }

  @Test
  void failedWriteReleasesPermitWithoutClosingOriginalTurn() throws Exception {
    fail = true;
    var flight = start("failed");
    events.subscribe(login(1), "failed");
    released();
    fail = false;
    flight.publish(Stage.SEARCHING, null);
    events.subscribe(login(1), "failed");
    assertEquals(Stage.SEARCHING, sent.poll(1, TimeUnit.SECONDS).stage());
    flight.finish(Stage.DONE);
    released();
    assertFalse(sent.isEmpty());
  }
}
