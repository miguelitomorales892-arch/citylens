package com.citylens.agent.dto;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;

/** 只携带站内定义的安全错误，不保留原始载荷或底层异常。 */
public final class TurnFailure extends RuntimeException {
  public enum Stage {
    PRE_HANDLE, INPUT, THROTTLE, BEGIN, LOOKUP, COMMIT, CONFIRM, SERVICE
  }

  private final int status;
  private final Stage stage;
  private final String reason;

  public TurnFailure(int status) {
    this(status, Stage.SERVICE, "internal");
  }

  private TurnFailure(int status, Stage stage, String reason) {
    super(
        switch (status) {
          case 400 -> "对话请求格式有误";
          case 401 -> "请先登录";
          case 404 -> "记录不可查看";
          case 409 -> "轮次或会话已变化，请刷新后重试";
          case 429 -> "助手繁忙，请稍后重试";
          default -> "助手暂不可用，可继续使用原页面";
        });
    this.status = status;
    this.stage = stage;
    this.reason = reason;
  }

  public static TurnFailure unavailable(Stage stage, Exception failure) {
    if (stage == Stage.SERVICE || stage == Stage.INPUT) {
      return new TurnFailure(503, stage, "internal");
    }
    String reason =
        switch (failure) {
          case QueryTimeoutException ignored -> "redis_timeout";
          case RedisConnectionFailureException ignored -> "redis_connection";
          case DataAccessException ignored -> "redis_error";
          default -> "internal";
        };
    return new TurnFailure(503, stage, reason);
  }

  public static TurnFailure expiredGrant() {
    return new TurnFailure(503, Stage.BEGIN, "redis_timeout");
  }

  public Stage stage() {
    return stage;
  }

  public String reason() {
    return reason;
  }

  public int status() {
    return status;
  }
}
