package com.citylens.cache;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.ServletException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestCacheScopeTest {
  @Test
  void filterCleansUpEvenOnExceptionAndNextRequestStartsEmpty() throws Exception {
    RequestCacheFilter filter = new RequestCacheFilter();
    // Boot 4 的真实过滤器和 Spring 7 的模拟请求都基于 Jakarta Servlet。
    // 过滤链抛出和断言捕获必须使用同一种异常，才能验证异常退出后请求缓存也已清理。
    assertThrows(
        ServletException.class,
        () ->
            filter.doFilter(
                new MockHttpServletRequest(),
                new MockHttpServletResponse(),
                (req, res) -> {
                  assertTrue(RequestCacheScope.active());
                  RequestCacheScope.put("one", new CacheSnapshot("{}", Long.MAX_VALUE, true));
                  throw new ServletException("test failure");
                }));
    assertFalse(RequestCacheScope.active());
    assertNull(RequestCacheScope.get("one"));
    filter.doFilter(
        new MockHttpServletRequest(),
        new MockHttpServletResponse(),
        (req, res) -> assertNull(RequestCacheScope.get("one")));
    assertFalse(RequestCacheScope.active());
  }

  @Test
  void nestedScopeRestoresOuterAndNeverLeaksIntoWorker() throws Exception {
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try (RequestCacheScope outer = RequestCacheScope.open()) {
      CacheSnapshot original = new CacheSnapshot("{}", Long.MAX_VALUE, true);
      RequestCacheScope.put("one", original);
      try (RequestCacheScope inner = RequestCacheScope.open()) {
        assertNull(RequestCacheScope.get("one"));
      }
      assertSame(original, RequestCacheScope.get("one"));
      assertFalse(worker.submit(RequestCacheScope::active).get(2, TimeUnit.SECONDS));
    } finally {
      worker.shutdownNow();
    }
    assertFalse(RequestCacheScope.active());
  }
}
