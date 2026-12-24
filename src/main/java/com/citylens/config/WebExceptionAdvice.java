package com.citylens.config;

import com.citylens.dto.Result;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class WebExceptionAdvice {

  @ExceptionHandler(LoginRedis.Unavailable.class)
  public void loginUnavailable(LoginRedis.Unavailable e, HttpServletResponse response)
      throws IOException {
    LoginIncident.reject(
        response, e.step.name().toLowerCase(Locale.ROOT), e.reason, e.elapsedNanos);
  }

  @ExceptionHandler(RuntimeException.class)
  public Result handleRuntimeException(RuntimeException e) {
    log.error(e.toString(), e);
    return Result.fail("服务器异常");
  }
}
