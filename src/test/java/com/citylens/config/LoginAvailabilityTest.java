package com.citylens.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.citylens.dto.UserDTO;
import com.citylens.utils.RefreshTokenInterceptor;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

class LoginAvailabilityTest {
  @Test
  void shortBurstWaitsForARefreshSlotWithoutIssuingAnotherRedisCommand() throws Exception {
    var calls = new AtomicInteger();
    var redis =
        new StringRedisTemplate() {
          @Override
          @SuppressWarnings("unchecked")
          public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            calls.incrementAndGet();
            return (T) List.of("42", "buyer", "");
          }
        };
    var auth = new RefreshTokenInterceptor(redis);
    var permits = (Semaphore) ReflectionTestUtils.getField(auth, "permits");
    assertEquals(64, permits.drainPermits());
    var request = new MockHttpServletRequest("POST", "/voucher-order/seckill/1");
    request.addHeader("authorization", "test-token");
    try (var pool = Executors.newSingleThreadExecutor()) {
      var pending =
          pool.submit(
              () -> {
                try {
                  return auth.preHandle(request, new MockHttpServletResponse(), auth)
                      && UserHolder.getUser().getId() == 42L;
                } finally {
                  UserHolder.removeUser();
                }
              });
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (!pending.isDone() && !permits.hasQueuedThreads() && System.nanoTime() < deadline) {
        Thread.sleep(1);
      }
      assertTrue(permits.hasQueuedThreads());
      assertEquals(0, calls.get());
      permits.release();
      assertTrue(pending.get(2, TimeUnit.SECONDS));
      assertEquals(1, calls.get());
      assertEquals(1, permits.availablePermits());
    }
  }

  @Test
  void refreshRejectsBeforeRedisAndHoldsOnePermitAcrossBothAttempts() throws Exception {
    var attempts = new AtomicInteger();
    var logger = (Logger) LoggerFactory.getLogger(LoginIncident.class);
    var events = new ListAppender<ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    var meters = new SimpleMeterRegistry();
    try {
      var redis =
          new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
              assertEquals(64, meters.get("citylens.auth.refresh.active").gauge().value());
              if (attempts.incrementAndGet() == 1) {
                throw new QueryTimeoutException("secret-command");
              }
              throw new RedisConnectionFailureException("secret-address");
            }
          };
      var auth = new RefreshTokenInterceptor(redis, redis, meters);
      var permits = (Semaphore) ReflectionTestUtils.getField(auth, "permits");
      assertEquals(64, permits.drainPermits());
      var request = new MockHttpServletRequest("GET", "/user/me");
      assertTrue(auth.preHandle(request, new MockHttpServletResponse(), auth));
      request.addHeader("authorization", "secret-token");
      UserHolder.saveUser(new UserDTO());
      var busy = new MockHttpServletResponse();
      assertFalse(auth.preHandle(request, busy, auth));
      assertNull(UserHolder.getUser());
      verifyIncident(busy, events.list.getFirst(), "busy");
      assertEquals(0, attempts.get());
      assertEquals(0, permits.availablePermits());
      permits.release();
      var down = new MockHttpServletResponse();
      assertFalse(auth.preHandle(request, down, auth));
      verifyIncident(down, events.list.getLast(), "connection");
      assertEquals(2, events.list.size());
      assertEquals(2, attempts.get());
      assertEquals(1, permits.availablePermits());
      assertEquals(63, meters.get("citylens.auth.refresh.active").gauge().value());
      for (String reason : List.of("busy", "connection")) {
        assertEquals(1, meters.get("citylens.auth.refresh").tag("outcome", reason).timer().count());
      }
    } finally {
      UserHolder.removeUser();
      logger.detachAppender(events);
      events.stop();
      meters.close();
    }
  }

  private static void verifyIncident(
      MockHttpServletResponse response, ILoggingEvent entry, String reason) throws Exception {
    assertEquals(503, response.getStatus());
    assertEquals("private, no-store", response.getHeader("Cache-Control"));
    assertEquals("unavailable", response.getHeader("X-CityLens-Auth"));
    String event = response.getHeader("X-CityLens-Event");
    assertTrue(event.matches("[a-f0-9]{32}"));
    assertFalse(response.getContentAsString().contains("secret"));
    assertNull(entry.getThrowableProxy());
    String expected =
        "citylens[.]auth[.]unavailable event="
            + event
            + " stage=refresh reason="
            + reason
            + " elapsed_ms=[0-9]+";
    assertTrue(entry.getFormattedMessage().matches(expected));
  }

  @Test
  void writeRejectionAndTimeoutNeverReplayOrLeakPermits() throws Exception {
    var shared = new LettuceConnectionFactory();
    shared.afterPropertiesSet();
    var attempts = new AtomicInteger();
    var meters = new SimpleMeterRegistry();
    try (var login = new LoginRedis(shared)) {
      var redis =
          new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
              attempts.incrementAndGet();
              assertEquals(16, meters.get("citylens.auth.write.active").gauge().value());
              throw new QueryTimeoutException("secret-command");
            }
          };
      ReflectionTestUtils.setField(login, "metrics", meters);
      ReflectionTestUtils.setField(login, "login", redis);
      login.observeWrites();
      var permits = (Semaphore) ReflectionTestUtils.getField(login, "permits");
      assertEquals(16, permits.drainPermits());
      for (String reason : List.of("busy", "timeout")) {
        if ("timeout".equals(reason)) {
          permits.release();
        }
        var failure =
            assertThrows(
                LoginRedis.Unavailable.class,
                () -> login.execute(LoginRedis.Step.PHONE_VERIFY, List.of("secret"), "secret"));
        assertEquals(reason, failure.reason);
        var response = new MockHttpServletResponse();
        new WebExceptionAdvice().loginUnavailable(failure, response);
        assertEquals(503, response.getStatus());
        assertEquals("unavailable", response.getHeader("X-CityLens-Auth"));
        assertTrue(response.getHeader("X-CityLens-Event").matches("[a-f0-9]{32}"));
        assertFalse(response.getContentAsString().contains("secret"));
        int expected = "busy".equals(reason) ? 0 : 1;
        assertEquals(expected, attempts.get());
        assertEquals(expected, permits.availablePermits());
        assertEquals(
            1,
            meters
                .get("citylens.login.redis")
                .tags("stage", "phone_verify", "outcome", reason)
                .timer()
                .count());
      }
    } finally {
      meters.close();
      shared.destroy();
    }
  }
}
