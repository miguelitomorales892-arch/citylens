package com.citylens.messaging;

/** 消息类型与逻辑消费组；名称同时是数据库和消息中的稳定协议值。 */
public enum BusinessEventType {
  FEED("feed"),
  LIKE("relations"),
  FOLLOW("relations"),
  MEDIA_DELETE("media"),
  SHOP_INVALIDATE("cache"),
  // 位置索引按分类存储，与按店铺存储的详情使用不同的聚合 ID。
  SHOP_GEO_INVALIDATE("cache"),
  // 券目录和店铺详情分开失效，发券不必清空店铺详情的热点缓存。
  VOUCHER_LIST_INVALIDATE("cache"),
  SECKILL_PUBLISH("activities"),
  SECKILL_RETRY("activities"),
  SECKILL_FULFILL("fulfillment"),
  ORDER_EXPIRE("deadlines"),
  ORDER_CREATED("orders"),
  ORDER_PAID("orders"),
  ORDER_CLOSED("orders");

  private final String consumerGroup;

  BusinessEventType(String consumerGroup) {
    this.consumerGroup = consumerGroup;
  }

  public String getConsumerGroup() {
    return consumerGroup;
  }

  public static BusinessEventType from(String kind) {
    for (BusinessEventType type : values()) {
      if (type.name().equals(kind)) {
        return type;
      }
    }
    throw new IllegalArgumentException("未知事件类型: " + kind);
  }
}
