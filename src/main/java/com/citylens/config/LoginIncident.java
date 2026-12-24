package com.citylens.config;

import cn.hutool.json.JSONUtil;
import com.citylens.dto.Result;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;

/** 登录通道的暂时故障。只接收内部阶段、分类和耗时，不传请求或异常正文。 */
@Slf4j
public final class LoginIncident {
  private static final String BODY = JSONUtil.toJsonStr(Result.fail("登录服务暂不可用，请稍后再试"));

  private LoginIncident() {}

  public static boolean reject(
      HttpServletResponse response, String stage, String reason, long elapsedNanos)
      throws IOException {
    String event = UUID.randomUUID().toString().replace("-", "");
    log.warn(
        "citylens.auth.unavailable event={} stage={} reason={} elapsed_ms={}",
        event,
        stage,
        reason,
        TimeUnit.NANOSECONDS.toMillis(elapsedNanos));
    response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
    response.setHeader("Cache-Control", "private, no-store");
    response.setHeader("X-CityLens-Auth", "unavailable");
    response.setHeader("X-CityLens-Event", event);
    response.setContentType("application/json;charset=UTF-8");
    response.getWriter().write(BODY);
    return false;
  }
}
