package com.citylens.agent.security;

import com.citylens.agent.tools.AgentLimit;
import com.citylens.dto.Result;
import io.micrometer.core.instrument.MeterRegistry;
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
import tools.jackson.databind.json.JsonMapper;

/** 单独限制对话入口的在途数，在原站鉴权拒绝之前设置禁止缓存。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class AgentRequestFilter extends OncePerRequestFilter {
  private final Semaphore requests = new Semaphore(16);
  private final Semaphore subscriptions = new Semaphore(4);
  private final MeterRegistry meters;
  private static final byte[] BUSY = new JsonMapper().writeValueAsBytes(Result.fail("助手繁忙，请稍后重试"));

  public AgentRequestFilter(MeterRegistry meters) {
    this.meters = meters;
  }

  @Bean
  FilterRegistrationBean<AgentRequestFilter> agentRegistration() {
    FilterRegistrationBean<AgentRequestFilter> registration = new FilterRegistrationBean<>(this);
    registration.addUrlPatterns("/agent/turns", "/agent/turns/*", "/agent/notes");
    return registration;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    response.setHeader("Cache-Control", "private, no-store");
    // 建连不占提问和撤权的许可。异步连接另由 TurnProgress 持有至终止。
    Semaphore permits =
        request.getRequestURI().endsWith("/events") ? subscriptions : requests;
    if (!permits.tryAcquire()) {
      AgentLimit.REQUEST_CONCURRENCY.record(meters);
      response.setStatus(429);
      response.setContentType("application/json;charset=UTF-8");
      response.getOutputStream().write(BUSY);
      return;
    }
    try {
      chain.doFilter(request, response);
    } finally {
      permits.release();
    }
  }
}
