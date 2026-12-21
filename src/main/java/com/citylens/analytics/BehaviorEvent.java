package com.citylens.analytics;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

@Data
// 兼容同一主版本未来增加的可选字段。未知版本仍由 validate 拒绝，禁止用错误口径累计。
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BehaviorEvent {
  private int schemaVersion = 1;
  private String eventId;
  private long shopId;
  private Long userId;
  private String action;

  // 旧消息没有这些字段，不能用当前店铺或用户猜测历史归属。新消息显式记录触发来源和业务对象。
  private String source;
  private Long objectId;
  private String visitorId;

  /** 事件发生时间，Unix 毫秒；保留 occurredAt 作为 JSON 协议字段。 */
  private long occurredAt;

  public BehaviorEvent() {}

  // Jackson 3 在编译保留参数名时会推断出这个有参构造器，并尝试从 JSON 获取 occurredAtMillis。
  // 存量 Kafka 消息和 Outbox 记录只有 occurredAt，缺少的 long 参数会让整条消息解析失败。
  // 仅禁止 Jackson 选用此构造器，让它通过无参构造器和 setter 绑定原字段。业务代码仍可直接
  // new BehaviorEvent(...)。Jackson 3 继续沿用 com.fasterxml.jackson.annotation 包中的注解。
  @JsonCreator(mode = JsonCreator.Mode.DISABLED)
  public BehaviorEvent(
      String eventId, long shopId, Long userId, String action, long occurredAtMillis) {
    this.eventId = eventId;
    this.shopId = shopId;
    this.userId = userId;
    this.action = action;
    this.occurredAt = occurredAtMillis;
  }

  /** 新生产者统一使用第二版。旧构造器保留给存量消息，便于原样重放并核对数据库回执。 */
  public static BehaviorEvent current(
      String eventId,
      long shopId,
      Long userId,
      String action,
      long occurredAt,
      String source,
      long objectId,
      String visitorId) {
    BehaviorEvent event = new BehaviorEvent(eventId, shopId, userId, action, occurredAt);
    event.schemaVersion = 2;
    event.source = source;
    event.objectId = objectId;
    event.visitorId = visitorId;
    event.validate();
    return event;
  }

  public void validate() {
    if ((schemaVersion != 1 && schemaVersion != 2)
        || eventId == null
        || eventId.isBlank()
        || eventId.length() > 64
        || (shopId <= 0 && !(shopId == 0 && schemaVersion == 2 && "FOLLOW".equals(action)))
        || (userId != null && userId <= 0)
        || occurredAt <= 0
        || occurredAt > System.currentTimeMillis() + 60000
        || action == null) {
      throw new IllegalArgumentException("行为事件格式无效");
    }
    if (schemaVersion == 1) {
      if (source != null
          || objectId != null
          || visitorId != null
          || !("VISIT".equals(action) || "ORDER".equals(action) || "PAID".equals(action))) {
        throw new IllegalArgumentException("旧协议不能混入新版身份");
      }
      return;
    }
    // 匿名标识和登录用户分开，防止将两个统计口径混入同一条访问。订单必须有明确买家。
    // 关注的目标是用户，不能将其错误归属到该用户发过笔记的某家店。0 只表示全站范围。
    boolean validSource =
        switch (action) {
          case "VISIT" -> "SHOP".equals(source) && Long.valueOf(shopId).equals(objectId);
          case "ORDER", "PAID" -> "ORDINARY".equals(source) || "SECKILL".equals(source);
          case "LIKE", "COMMENT" -> "BLOG".equals(source);
          case "FOLLOW" -> shopId == 0 && "USER".equals(source);
          case "CLAIM" -> "SECKILL".equals(source);
          case "USE", "REFUND" -> "ORDER".equals(source);
          default -> false;
        };
    if (objectId == null
        || objectId <= 0
        || (visitorId != null && (userId != null || !visitorId.matches("[A-Za-z0-9]{32}")))
        || !validSource
        || (!"VISIT".equals(action) && userId == null)) {
      throw new IllegalArgumentException("行为对象或身份不匹配");
    }
  }
}
