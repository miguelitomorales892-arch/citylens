package com.citylens.messaging;

import com.citylens.service.IBusinessEventService;
import com.citylens.service.impl.BusinessEventServiceImpl;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Component
@ConditionalOnProperty(name = "citylens.mq.enabled", havingValue = "true")
public class RocketMqTransport implements EventPublisher {
  // Spring Boot 4 自动配置的 JSON 映射器属于 tools.jackson。构造器继续注入同一个实例，
  // 发送时写 UTF-8 JSON 字节，接收时按原 BusinessEvent 字段解析，保留存量消息的事件身份。
  private final ObjectMapper json;
  private final IBusinessEventService handler;
  private final MeterRegistry metrics;
  private final AtomicInteger connected = new AtomicInteger();
  private final List<DefaultMQPushConsumer> consumers = new ArrayList<>();
  private DefaultMQProducer producer;

  @Value("${citylens.mq.nameserver:127.0.0.1:9876}")
  private String nameserver;

  @Value("${citylens.mq.group-prefix:citylens}")
  private String prefix;

  @Value("${citylens.mq.business-topic:CityLensBusiness}")
  private String businessTopic;

  @Value("${citylens.mq.deadline-topic:CityLensOrderDeadline}")
  private String deadlineTopic;

  @Value("${citylens.mq.consumer-enabled:true}")
  private boolean consumerEnabled;

  @Value("${citylens.mq.send-timeout-ms:3000}")
  private int timeout;

  public RocketMqTransport(
      ObjectMapper json, IBusinessEventService handler, MeterRegistry metrics) {
    this.json = json;
    this.handler = handler;
    this.metrics = metrics;
    metrics.gauge("citylens.mq.client.started", connected);
  }

  @EventListener(ContextRefreshedEvent.class)
  public synchronized void start() {
    if (producer != null) {
      return;
    }
    try {
      producer = new DefaultMQProducer(prefix + "-relay");
      producer.setNamesrvAddr(nameserver);
      producer.setInstanceName(UUID.randomUUID().toString());
      producer.setSendMsgTimeout(timeout);
      producer.setVipChannelEnabled(false);
      producer.setRetryTimesWhenSendFailed(0);
      producer.start();
      if (consumerEnabled) {
        subscribe("feed", "FEED", businessTopic);
        subscribe("relations", "LIKE || FOLLOW", businessTopic);
        subscribe("media", "MEDIA_DELETE", businessTopic);
        // 与本地投递使用同一消费组，避免启用 RocketMQ 后目录重试事件无人接收。
        // 分类索引和详情共用缓存消费组，三类任务都须订阅才能完成提交失败后的重试。
        subscribe(
            "cache",
            "SHOP_INVALIDATE || VOUCHER_LIST_INVALIDATE || SHOP_GEO_INVALIDATE",
            businessTopic);
        subscribe("activities", "SECKILL_PUBLISH || SECKILL_RETRY", businessTopic);
        subscribe("fulfillment", "SECKILL_FULFILL", businessTopic);
        subscribe("orders", "ORDER_CREATED || ORDER_PAID || ORDER_CLOSED", businessTopic);
        subscribe("deadlines", "ORDER_EXPIRE", deadlineTopic);
      }
      connected.set(1);
    } catch (Exception failure) {
      stop();
      throw new IllegalStateException("RocketMQ 初始化失败，请检查 Nameserver 和 Topic", failure);
    }
  }

  private void subscribe(String group, String tags, String topic) throws Exception {
    DefaultMQPushConsumer consumer = new DefaultMQPushConsumer(prefix + "-" + group);
    consumer.setNamesrvAddr(nameserver);
    consumer.setInstanceName(UUID.randomUUID().toString());
    consumer.setVipChannelEnabled(false);
    consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
    consumer.setConsumeMessageBatchMaxSize(1);
    consumer.setConsumeThreadMin(1);
    consumer.setConsumeThreadMax(2);
    consumer.setMaxReconsumeTimes(16);
    consumer.subscribe(topic, tags);
    consumer.registerMessageListener(
        (MessageListenerConcurrently)
            (messages, context) -> {
              for (MessageExt message : messages) {
                BusinessEvent event = null;
                String payload = new String(message.getBody(), StandardCharsets.UTF_8);
                try {
                  event = json.readValue(payload, BusinessEvent.class);
                  handler.consume(event, group);
                } catch (RuntimeException failure) {
                  // Jackson 3 的 JacksonException 已是运行时异常，旧的 instanceof RuntimeException
                  // 会把解码错误直接透传。仅在还未解析出事件时恢复原有“消息格式错误”摘要，
                  // 已进入业务处理的异常保留原因，仍由下方的持久化结果决定是否通知 Broker 重投。
                  RuntimeException error =
                      event == null && failure instanceof JacksonException
                          ? new IllegalArgumentException("消息格式错误", failure)
                          : failure;
                  metrics
                      .counter("citylens.mq.consumptions", "group", group, "result", "retry")
                      .increment();
                  try {
                    if (handler.recordConsumptionFailure(
                        event,
                        group,
                        message.getMsgId(),
                        payload,
                        error,
                        message.getReconsumeTimes() + 1)) {
                      continue;
                    }
                  } catch (RuntimeException storageFailure) {
                    log.warn("消息 {} 的失败状态尚未持久化，保持重试", message.getMsgId());
                  }
                  return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                }
              }
              return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            });
    consumers.add(consumer);
    consumer.start();
  }

  @Override
  public void publish(BusinessEvent event) {
    if (connected.get() == 0) {
      throw new IllegalStateException("RocketMQ 客户端尚未启动");
    }
    String group = BusinessEventServiceImpl.resolveConsumerGroup(event.getKind());
    try {
      Message message =
          new Message(
              "deadlines".equals(group) ? deadlineTopic : businessTopic,
              event.getKind(),
              "outbox:" + event.getEventId(),
              json.writeValueAsBytes(event));
      message.putUserProperty("eventId", String.valueOf(event.getEventId()));
      message.putUserProperty("aggregateId", String.valueOf(event.getAggregateId()));
      if (event.getDeliverAt() != null && event.getDeliverAt() > System.currentTimeMillis()) {
        if (event.getDeliverAt() - System.currentTimeMillis() > 86400000L) {
          throw new IllegalArgumentException("订单延迟超过本地 Broker 配置的 24 小时范围");
        }
        message.setDeliverTimeMs(event.getDeliverAt());
      }
      if (producer.send(message).getSendStatus() != SendStatus.SEND_OK) {
        throw new IllegalStateException("Broker 未确认消息可靠写入");
      }
    } catch (Exception failure) {
      throw new IllegalStateException("RocketMQ 投递结果未确认", failure);
    }
  }

  // Boot 4 使用 jakarta.annotation.PreDestroy 识别销毁回调。容器关闭时先停止订阅再关闭生产者，
  // 保证重启或集成测试切换上下文时，上一批消费者不会继续占用连接并抢收同组消息。
  @PreDestroy
  public synchronized void stop() {
    connected.set(0);
    for (DefaultMQPushConsumer consumer : consumers) {
      consumer.shutdown();
    }
    consumers.clear();
    if (producer != null) {
      producer.shutdown();
      producer = null;
    }
  }
}
