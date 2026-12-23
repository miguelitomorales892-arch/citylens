package com.citylens.config;

import com.citylens.dto.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class WebExceptionAdvice {

  @ExceptionHandler(LoginRedis.Unavailable.class)
  @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
  public Result<?> loginUnavailable(LoginRedis.Unavailable e) {
    // 只记录预定义阶段和结果，不能把带验证码或身份信息的 Redis 命令写入日志。
    log.warn("Login Redis unavailable: {}", e.getMessage());
    return Result.fail("登录服务暂不可用，请稍后再试");
  }

  @ExceptionHandler(RuntimeException.class)
  public Result handleRuntimeException(RuntimeException e) {
    log.error(e.toString(), e);
    return Result.fail("服务器异常");
  }
}
