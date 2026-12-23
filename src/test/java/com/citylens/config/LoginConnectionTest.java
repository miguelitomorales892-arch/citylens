package com.citylens.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.citylens.auth.AdminPolicy;
import com.citylens.reliability.AccessGuard;
import com.citylens.reliability.RateLimiter;
import com.citylens.utils.RefreshTokenInterceptor;
import com.citylens.utils.UserHolder;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.protocol.ProtocolVersion;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

/** 两条 TCP 连接指向同一实例。只让一条连接上的命令回包停滞，不暂停整个 Redis。 */
class LoginConnectionTest {
  private final AtomicReference<Socket> stalled = new AtomicReference<>();
  private final List<Integer> attempts = new CopyOnWriteArrayList<>();

  @Test
  void queuedLoginWritesReleaseTheHandshakeLockAfterTheFirstSuccess() throws Exception {
    var shared = new LettuceConnectionFactory();
    shared.afterPropertiesSet();
    var metrics = new SimpleMeterRegistry();
    try (var login = new LoginRedis(shared);
        var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      var lock = (ReentrantLock) ReflectionTestUtils.getField(login, "handshake");
      var held = new CopyOnWriteArrayList<Boolean>();
      var writer =
          new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
              held.add(lock.isHeldByCurrentThread());
              return script.getResultType().cast(1L);
            }
          };
      ReflectionTestUtils.setField(login, "metrics", metrics);
      ReflectionTestUtils.setField(login, "login", writer);
      var results = new ArrayList<Future<Boolean>>();
      var limits = new RateLimiter(writer, login);
      // 先让两个请求都看到冷连接，避免用命令耗时猜测两次限流是否串行。
      lock.lock();
      try {
        for (int i = 0; i < 2; i++) {
          results.add(tasks.submit(() -> limits.allowLogin("auth-ip:local", 30, 60000)));
        }
        long start = System.nanoTime();
        while (lock.getQueueLength() < 2
            && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1)) {
          Thread.sleep(1);
        }
        assertEquals(2, lock.getQueueLength());
      } finally {
        lock.unlock();
      }
      for (var result : results) {
        assertTrue(result.get(2, TimeUnit.SECONDS));
      }
      assertEquals(List.of(true, false), held);
    } finally {
      metrics.close();
      shared.destroy();
    }
  }

  @Test
  void firstLoginDoesNotWaitForSharedTimeoutOrRepeatTheIpCharge() throws Exception {
    var client =
        LettuceClientConfiguration.builder()
            .clientOptions(ClientOptions.builder().protocolVersion(ProtocolVersion.RESP2).build())
            .commandTimeout(Duration.ofSeconds(4))
            .build();
    try (var tasks = Executors.newVirtualThreadPerTaskExecutor();
        var listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        var context = new AnnotationConfigApplicationContext()) {
      var endpoint = new RedisStandaloneConfiguration("127.0.0.1", listener.getLocalPort());
      var shared = new LettuceConnectionFactory(endpoint, client);
      context.registerBean(LettuceConnectionFactory.class, () -> shared);
      context.registerBean(StringRedisTemplate.class, () -> new StringRedisTemplate(shared));
      context.register(SimpleMeterRegistry.class, LoginRedis.class, RateLimiter.class);
      context.refresh();
      tasks.submit(
          () -> {
            Socket socket = listener.accept();
            return respond(socket);
          });
      var guard = new AccessGuard(context.getBean(RateLimiter.class), new AdminPolicy(""));
      var request = new MockHttpServletRequest("POST", "/user/login");
      var response = new MockHttpServletResponse();
      long start = System.nanoTime();
      assertThrows(LoginRedis.Unavailable.class, () -> guard.preHandle(request, response, guard));
      assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1800);
      assertEquals(1, attempts.size());
      assertEquals(4, shared.getClientConfiguration().getCommandTimeout().toSeconds());
      var metrics = context.getBean(SimpleMeterRegistry.class);
      assertEquals(
          1,
          metrics
              .get("citylens.login.redis")
              .tags("stage", "ip_limit", "outcome", "timeout")
              .timer()
              .count());
    }
  }

  @Test
  void aStuckConnectionDoesNotTrapTheOnlyRetry() throws Exception {
    var options = ClientOptions.builder().protocolVersion(ProtocolVersion.RESP2).build();
    var client = LettuceClientConfiguration.builder().clientOptions(options).build();
    try (var tasks = Executors.newVirtualThreadPerTaskExecutor();
        var listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      var endpoint = new RedisStandaloneConfiguration("127.0.0.1", listener.getLocalPort());
      var shared = new LettuceConnectionFactory(endpoint, client);
      shared.afterPropertiesSet();
      tasks.submit(
          () -> {
            while (!listener.isClosed()) {
              Socket socket = listener.accept();
              tasks.submit(() -> respond(socket));
            }
            return null;
          });
      try (var login = new LoginRedis(shared)) {
        var auth = wiredInterceptor(login);
        authenticate(auth, "warm");
        authenticate(auth, "warm");
        authenticate(auth, "stall");
        assertEquals(2, attempts.size());
        assertEquals(2, attempts.stream().distinct().count());

        // 同一连接仍不回包。24 个新请求中，12 个直达健康连接，其余各重读一次。
        var pending = new ArrayList<Future<Void>>();
        for (int i = 0; i < 24; i++) {
          pending.add(
              tasks.submit(
                  () -> {
                    authenticate(auth, "stall");
                    return null;
                  }));
        }
        for (var pendingRead : pending) {
          pendingRead.get(2, TimeUnit.SECONDS);
        }
        assertEquals(2 + 24 + 12, attempts.size());
        assertEquals(2, attempts.stream().distinct().count());
      } finally {
        shared.destroy();
        UserHolder.removeUser();
      }
    }
  }

  private static RefreshTokenInterceptor wiredInterceptor(LoginRedis login) {
    var mvc = new MvcConfig();
    ReflectionTestUtils.setField(mvc, "loginRedis", login);
    ReflectionTestUtils.setField(mvc, "accessGuard", mock(AccessGuard.class));
    var result = new AtomicReference<RefreshTokenInterceptor>();
    mvc.addInterceptors(
        new InterceptorRegistry() {
          @Override
          public InterceptorRegistration addInterceptor(HandlerInterceptor interceptor) {
            if (interceptor instanceof RefreshTokenInterceptor refresh) {
              result.set(refresh);
            }
            return super.addInterceptor(interceptor);
          }
        });
    assertNotNull(result.get());
    return result.get();
  }

  private static void authenticate(RefreshTokenInterceptor auth, String token) throws Exception {
    var request = new MockHttpServletRequest("GET", "/user/me");
    request.addHeader("authorization", token);
    assertTrue(auth.preHandle(request, new MockHttpServletResponse(), auth));
    assertEquals(42L, UserHolder.getUser().getId());
    UserHolder.removeUser();
  }

  private Void respond(Socket socket) throws IOException {
    try (socket;
        var input = new BufferedInputStream(socket.getInputStream())) {
      socket.setSoTimeout(5000);
      while (input.read() == '*') {
        int size = length(input);
        var command = new ArrayList<String>();
        for (int i = 0; i < size; i++) {
          if (input.read() != '$') {
            throw new IOException("expected RESP bulk string");
          }
          command.add(new String(input.readNBytes(length(input)), StandardCharsets.UTF_8));
          input.readNBytes(2);
        }
        if (command.contains("login:token:stall") || command.contains("limit:auth-ip:127.0.0.1")) {
          stalled.compareAndSet(null, socket);
          attempts.add(socket.getPort());
        }
        if (socket != stalled.get()) {
          String reply =
              switch (command.getFirst()) {
                case "PING" -> "+PONG\r\n";
                case "EVALSHA" -> "*3\r\n$2\r\n42\r\n$3\r\nfoo\r\n$0\r\n\r\n";
                default -> "+OK\r\n";
              };
          socket.getOutputStream().write(reply.getBytes(StandardCharsets.US_ASCII));
        }
      }
    }
    return null;
  }

  private static int length(InputStream input) throws IOException {
    int size = 0;
    int next;
    while ((next = input.read()) >= '0' && next <= '9') {
      size = 10 * size + next - '0';
    }
    if (next != '\r' || input.read() != '\n') {
      throw new IOException("invalid RESP length");
    }
    return size;
  }
}
