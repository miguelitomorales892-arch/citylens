package com.citylens.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.utils.RefreshTokenInterceptor;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class LoginRedisTest {
  @Test
  void concurrentColdStartDoesNotMultiplyTheHandshakeTimeout() throws Exception {
    // 只让本机内核接收 TCP，不回答任何 Redis 握手。旧实现串行建连会逐个等待。
    try (ServerSocket silent = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))) {
      var shared = new LettuceConnectionFactory("127.0.0.1", silent.getLocalPort());
      shared.afterPropertiesSet();
      try (var login = new LoginRedis(shared);
          var requests = Executors.newVirtualThreadPerTaskExecutor()) {
        var auth = new RefreshTokenInterceptor(login.template(), login.alternateTemplate());
        var results = new ArrayList<Future<?>>();
        long start = System.nanoTime();
        for (int i = 0; i < 8; i++) {
          results.add(
              requests.submit(
                  () -> {
                    var request = new MockHttpServletRequest("GET", "/user/me");
                    request.addHeader("Authorization", "session");
                    var response = new MockHttpServletResponse();
                    assertFalse(auth.preHandle(request, response, this));
                    assertEquals(503, response.getStatus());
                    assertEquals("unavailable", response.getHeader("X-CityLens-Auth"));
                    return null;
                  }));
        }
        for (var result : results) {
          result.get();
        }
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 2000);
        assertTrue(shared.getClientConfiguration().getCommandTimeout().toSeconds() >= 60);
      } finally {
        shared.destroy();
      }
    }
  }
}
