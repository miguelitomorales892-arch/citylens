package com.citylens.config;

import com.citylens.reliability.AccessGuard;
import com.citylens.utils.RefreshTokenInterceptor;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

// Boot 4 使用 jakarta.annotation.Resource 注入 StringRedisTemplate，保留原有按名称优先的装配规则。
@Configuration
public class MvcConfig implements WebMvcConfigurer {

  @Resource
  private StringRedisTemplate stringRedisTemplate;

  @Resource
  private AccessGuard accessGuard;

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(accessGuard).addPathPatterns("/**").order(1);
    // token刷新的拦截器
    registry
        .addInterceptor(new RefreshTokenInterceptor(stringRedisTemplate))
        .addPathPatterns("/**")
        .order(0);
  }
}
