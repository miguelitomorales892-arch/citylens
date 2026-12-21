package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.service.IPaymentPostingService;
import com.citylens.service.IPaymentSimulationService;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 可控的渠道替身，延迟消息由测试者主动释放，不依赖真实时间或外部收款。 */
@Service
@RequiredArgsConstructor
public class PaymentSimulationServiceImpl implements IPaymentSimulationService {
  private static final Set<String> SCENARIOS =
      Set.of(
          "SUCCESS",
          "FAILURE",
          "DELAY",
          "DELIVER",
          "LOST",
          "QUERY",
          "QUERY_TIMEOUT",
          "WRONG_AMOUNT",
          "REFUND_FAILURE");
  private final ChannelPaymentMapper payments;
  private final IPaymentPostingService posting;

  @Value("${citylens.payment.mock-enabled:false}")
  private boolean enabled;

  @Value("${citylens.payment.sandbox-enabled:false}")
  private boolean sandbox;

  @Override
  @Transactional
  public Result<?> run(long orderId, long userId, String scenario) {
    if (!enabled || sandbox || scenario == null || !SCENARIOS.contains(scenario)) {
      return Result.fail("模拟场景不可用");
    }
    Map<String, Object> order = payments.lockOrder(orderId);
    if (order == null || ((Number) order.get("user_id")).longValue() != userId) {
      return Result.fail("订单不存在");
    }
    if (!(order.get("pay_value_snapshot") instanceof Number amount) || amount.longValue() <= 0) {
      return Result.fail("只支持带金额快照的付费订单");
    }
    // 模拟渠道、业务订单及测试流水固定对应。重复点击复用同一支付单，不再生成第二次扣款。
    String number = "M" + orderId;
    String trade = "test-" + number;
    long cents = amount.longValue();
    payments.create(orderId, "MOCK", number, cents);
    Map<String, Object> record = payments.lock(orderId);
    if (record == null || !"MOCK".equals(record.get("channel"))) {
      return Result.fail("禁止跨渠道模拟支付");
    }
    String state = String.valueOf(record.get("state"));
    if ("REFUND_FAILURE".equals(scenario) || "QUERY_TIMEOUT".equals(scenario)) {
      return Result.fail("模拟退款失败或查单超时，保留原状态");
    }
    if ("PAID".equals(state)) {
      return posting.settle(orderId, "MOCK", number, trade, cents);
    }
    if ("FAILURE".equals(scenario)) {
      if ("PENDING".equals(state)) {
        payments.update(orderId, "FAILED", null);
      }
      return Result.fail("模拟支付未成功");
    }
    if ("DELAY".equals(scenario) || "LOST".equals(scenario)) {
      // 渠道已经成功，但本地尚未收到通知。保留凭据，只能靠释放通知或主动查单完成入账。
      if (!"PENDING".equals(state)) {
        return Result.fail("模拟流水已存在");
      }
      payments.update(orderId, scenario, trade);
      return Result.ok(number);
    }
    if ("QUERY".equals(scenario) || "DELIVER".equals(scenario)) {
      if (!"DELAY".equals(state) && !("QUERY".equals(scenario) && "LOST".equals(state))) {
        return Result.fail("没有可恢复的支付结果");
      }
    } else if (!"PENDING".equals(state)) {
      return Result.fail("请按原渠道流水处理");
    }
    // 故意把通知金额增加一分。订单原金额不动，由公共入账流程拒绝这条通知。
    long received = "WRONG_AMOUNT".equals(scenario) ? cents + 1 : cents;
    return posting.settle(orderId, "MOCK", number, trade, received);
  }
}
