package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.enums.OrderStatus;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.service.IOrderLifecycleService;
import com.citylens.service.IOrderTransitionService;
import com.citylens.service.IPaymentPostingService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 回调可能比主动查询早或晚。两者先锁订单、再锁支付单，最终只允许提交一次权益。 */
@Service
@RequiredArgsConstructor
public class PaymentPostingServiceImpl implements IPaymentPostingService {
  private final ChannelPaymentMapper payments;
  private final IOrderTransitionService transitions;
  private final IOrderLifecycleService lifecycle;

  @Override
  @Transactional
  public Result<?> settle(long id, String channel, String paymentNo, String tradeNo, long cents) {
    Map<String, Object> order = payments.lockOrder(id);
    Map<String, Object> payment = payments.lock(id);
    if (order == null
        || payment == null
        || !channel.equals(payment.get("channel"))
        || !paymentNo.equals(payment.get("payment_no"))
        || cents <= 0
        || !Long.valueOf(cents).equals(order.get("pay_value_snapshot"))
        || ((Number) payment.get("amount_cents")).longValue() != cents
        || tradeNo == null
        || tradeNo.isBlank()) {
      return Result.fail("支付单或金额不一致");
    }
    Object previous = payment.get("channel_trade_no");
    if (previous != null && !tradeNo.equals(previous)) {
      return Result.fail("渠道流水号冲突");
    }
    if ("PAID".equals(payment.get("state"))) {
      return Result.ok(paymentNo);
    }
    // 关单已经成功或已过支付期限时留存差异，不重新发券。后续对账以这条流水追踪。
    if (((Number) order.get("due")).intValue() != 0
        || !transitions.move(
            id,
            OrderStatus.UNPAID,
            OrderStatus.PAID,
            "MOCK".equals(channel) ? "本地异常测试支付确认" : "沙箱支付确认",
            paymentNo)) {
      payments.update(id, "REVIEW", tradeNo);
      return Result.fail("支付结果待核对");
    }
    payments.update(id, "PAID", tradeNo);
    lifecycle.registerOrderPaidEvent(id, ((Number) order.get("user_id")).longValue());
    return Result.ok(paymentNo);
  }
}
