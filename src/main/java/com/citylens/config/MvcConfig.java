package com.citylens.config;

import com.citylens.reliability.AccessGuard;
import com.citylens.utils.RefreshTokenInterceptor;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

// 令牌刷新和登录入口各用专用通道，后续 AccessGuard 保持原先的限流和鉴权规则。
@Configuration
public class MvcConfig implements WebMvcConfigurer {

  @Resource
  private LoginRedis loginRedis;

  @Resource
  private AccessGuard accessGuard;

  @Resource
  private MeterRegistry metrics;

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(accessGuard).addPathPatterns("/**").order(1);
    // token刷新的拦截器
    registry
        .addInterceptor(
            new RefreshTokenInterceptor(
                loginRedis.template(), loginRedis.alternateTemplate(), metrics))
        .addPathPatterns("/**")
        .order(0);
  }
}
