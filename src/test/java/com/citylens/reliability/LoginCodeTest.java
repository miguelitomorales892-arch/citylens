package com.citylens.reliability;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.citylens.dto.LoginFormDTO;
import com.citylens.service.impl.UserServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class LoginCodeTest {
  @Test
  void rejectsCommaInPhonePrefixBeforeSendingOrVerifying() {
    UserServiceImpl service = new UserServiceImpl();
    RateLimiter limiter = mock(RateLimiter.class);
    ReflectionTestUtils.setField(service, "rateLimiter", limiter);
    LoginFormDTO form = new LoginFormDTO();
    form.setPhone("15," + "0".repeat(8));
    form.setCode("001234");
    assertFalse(service.sendCode(form.getPhone(), null).getSuccess());
    assertFalse(service.login(form, null).getSuccess());
    verifyNoInteractions(limiter);
  }

  @Test
  void sendAndLoginAreLimitedBeforeGeneratingOrConsumingCode() {
    UserServiceImpl service = new UserServiceImpl();
    RateLimiter limiter = mock(RateLimiter.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    ReflectionTestUtils.setField(service, "rateLimiter", limiter);
    ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
    assertFalse(service.sendCode("138" + "0".repeat(8), null).getSuccess());
    LoginFormDTO form = new LoginFormDTO();
    form.setPhone("138" + "0".repeat(8));
    form.setCode("731528");
    assertFalse(service.login(form, null).getSuccess());
    verifyNoInteractions(redis);
  }
}
