package com.citylens.reliability;

import com.citylens.config.LoginRedis;
import com.citylens.config.LoginRedis.Step;
import java.util.Collections;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class RateLimiter {
  private final StringRedisTemplate redis;
  private final LoginRedis login;
  private static final DefaultRedisScript<Long> SCRIPT = RedisScripts.number("rate-limit.lua");

  public RateLimiter(StringRedisTemplate redis, LoginRedis login) {
    this.redis = redis;
    this.login = login;
  }

  public boolean allowLogin(String key, int limit, long windowMillis) {
    Step step = key.startsWith("auth-ip:") ? Step.IP_LIMIT : Step.PHONE_LIMIT;
    return login.execute(
            step,
            Collections.singletonList("limit:" + key),
            String.valueOf(limit),
            String.valueOf(windowMillis))
        == 1;
  }

  public boolean allow(String key, int limit, long windowMillis) {
    return Long.valueOf(1)
        .equals(
            redis.execute(
                SCRIPT,
                Collections.singletonList("limit:" + key),
                String.valueOf(limit),
                String.valueOf(windowMillis)));
  }
}
