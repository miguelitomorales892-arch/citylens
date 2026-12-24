package com.citylens.agent.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.OncePerRequestFilter;

/** 登录拦截器拒绝时也不缓存。单独给结果查询保留额度。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class CheckoutFilter extends OncePerRequestFilter {
  private final Semaphore writes = new Semaphore(3);
  private final Semaphore lookups = new Semaphore(2);

  @Bean
  FilterRegistrationBean<CheckoutFilter> checkoutRegistration() {
    var bean = new FilterRegistrationBean<>(this);
    bean.addUrlPatterns("/agent/checkout/*");
    return bean;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    response.setHeader("Cache-Control", "private, no-store");
    var permits = request.getRequestURI().endsWith("/result") ? lookups : writes;
    if (!permits.tryAcquire()) {
      response.setStatus(429);
      response.setContentType("application/json;charset=UTF-8");
      response.getWriter().write("{\"success\":false,\"errorMsg\":\"请稍后查询\"}");
      return;
    }
    try {
      chain.doFilter(request, response);
    } finally {
      permits.release();
    }
  }
}
