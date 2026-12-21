package com.citylens.service.impl;

import com.citylens.analytics.BehaviorEvent;
import com.citylens.dto.Result;
import com.citylens.mapper.ActivityMapper;
import com.citylens.mapper.BehaviorMapper;
import com.citylens.service.IActivityService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** 业务提交只登记本地 Outbox，不等待 Kafka。发送失败由已有投递和回执机制负责恢复。 */
@Service
@RequiredArgsConstructor
public class ActivityServiceImpl implements IActivityService {
  private final BehaviorMapper journal;
  private final ActivityMapper activities;
  private final ObjectMapper json;
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

  @Value("${citylens.analytics.enabled:false}")
  private boolean enabled;

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void record(String action, long shop, long user, long object, String reference) {
    if (!enabled) {
      return;
    }
    // 事件编号只取本次不可变业务凭据。正文、手机号、凭证、登录令牌均不进入行为流。
    String source =
        switch (action) {
          case "LIKE", "COMMENT" -> "BLOG";
          case "FOLLOW" -> "USER";
          case "USE", "REFUND" -> "ORDER";
          case "CLAIM" -> "SECKILL";
          default -> throw new IllegalArgumentException("未知活动");
        };
    String eventId = action + ":" + reference;
    BehaviorEvent event =
        BehaviorEvent.current(
            eventId, shop, user, action, System.currentTimeMillis(), source, object, null);
    journal.insertOutboxEvent(eventId, shop, json.writeValueAsString(event));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void claim(long voucher, long user, long order) {
    if (!enabled) {
      return;
    }
    // 只取已登记预约对应的券，不用客户端填写的店铺编号。没有店铺归属的历史数据不虚构流量。
    Long shop = activities.voucherShop(voucher);
    if (shop != null && shop > 0) {
      record("CLAIM", shop, user, order, Long.toString(order));
    }
  }

  @Override
  public Result<Map<String, Object>> report(long shop, LocalDate from, LocalDate to) {
    if (shop < 0
        || from == null
        || to == null
        || from.isAfter(to)
        || from.getYear() < 1970
        || to.getYear() > 9999
        || to.isAfter(from.plusDays(30))) {
      return Result.fail("请选择连续 1 到 31 天");
    }
    // 使用次日零点作为排他上界，避免漏掉最后一秒内的毫秒。迟到事件按发生时间回到原窗口。
    long start = from.atStartOfDay(ZONE).toInstant().toEpochMilli();
    long end = to.plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli();
    var data = new LinkedHashMap<>(activities.metrics(shop, start, end));
    data.put("analytics_enabled", enabled);
    rate(data, "visit_order_rate", "converted_users", "logged_uv");
    rate(data, "claim_order_rate", "claim_orders", "claims");
    rate(data, "payment_rate", "paid_orders", "tracked_orders");
    rate(data, "use_rate", "used_orders", "paid_orders");
    return Result.ok(data);
  }

  private void rate(Map<String, Object> data, String field, String numerator, String denominator) {
    // 分母为空代表无样本，与有样本、零转化需要分开展示。分子分母必须使用相同对象口径。
    long count = ((Number) data.get(denominator)).longValue();
    data.put(field, count == 0 ? null : ((Number) data.get(numerator)).doubleValue() / count);
  }
}
