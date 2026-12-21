package com.citylens.cache;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

// Tomcat 11 的过滤器链接受 Jakarta Servlet 类型，签名保持一致才能覆盖框架的过滤方法。
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestCacheFilter extends OncePerRequestFilter {
  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    try (RequestCacheScope ignored = RequestCacheScope.open()) {
      chain.doFilter(request, response);
    }
  }
}
