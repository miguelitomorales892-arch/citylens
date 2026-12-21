package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.enums.OrderStatus;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.mapper.OrderRefundMapper;
import com.citylens.payment.SandboxClient;
import com.citylens.service.IActivityService;
import com.citylens.service.IInboxService;
import com.citylens.service.IOrderRefundService;
import com.citylens.service.IOrderTransitionService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 支付成功后券有两条互斥路径。先用短事务冻结使用权，再出事务调用渠道，最后按申请版本确认。 */
@Service
@RequiredArgsConstructor
public class OrderRefundServiceImpl implements IOrderRefundService {
  private final IInboxService inbox;
  private final IActivityService activity;
  private final ChannelPaymentMapper payments;
  private final OrderRefundMapper refunds;
  private final IOrderTransitionService transitions;
  private final TransactionTemplate tx;
  private final SandboxClient client;

  @Value("${citylens.payment.mock-enabled:false}")
  private boolean mock;

  @Value("${citylens.payment.sandbox-enabled:false}")
  private boolean sandbox;

  private record Request(
      long id, String payment, String refund, long cents, int attempt, boolean simulated) {}

  @Override
  public Result<?> refund(long orderId, long userId) {
    Request r = tx.execute(status -> prepare(orderId, userId));
    if (r == null) {
      return Result.fail("无可退支付记录、券已使用或已有申请正在处理");
    }
    if (r.attempt() == 0) {
      return Result.ok(r.refund());
    }
    // 网络等待期间不能长期持有数据库锁。退款中状态已经提交，此时核销即使抢到锁也会被拒绝。
    boolean accepted;
    try {
      accepted = r.simulated() || client.refund(r.payment(), r.refund(), r.cents());
    } catch (RuntimeException unknown) {
      return tx.execute(status -> finish(r, "UNKNOWN"));
    }
    return tx.execute(status -> finish(r, accepted ? "SUCCESS" : "FAILED"));
  }

  private Request prepare(long id, long user) {
    Map<String, Object> order = payments.lockOrder(id);
    if (order == null || ((Number) order.get("user_id")).longValue() != user) {
      return null;
    }
    int state = ((Number) order.get("status")).intValue();
    Map<String, Object> payment = payments.lock(id);
    // 免费券也标记为已领，历史演示订单可能根本没有收款。仅依赖状态码会制造无来源的退款。
    if (payment == null
        || !"PAID".equals(payment.get("state"))
        || payment.get("channel_trade_no") == null
        || !(order.get("pay_value_snapshot") instanceof Number value)
        || value.longValue() <= 0
        || value.longValue() != ((Number) payment.get("amount_cents")).longValue()) {
      return null;
    }
    boolean simulated = "MOCK".equals(payment.get("channel"));
    if (simulated ? (!mock || sandbox) : (!sandbox || !"ALIPAY".equals(payment.get("channel")))) {
      return null;
    }
    String paymentNo = payment.get("payment_no").toString();
    String number = "R" + id;
    int attempt = 1;
    Map<String, Object> previous = refunds.lock(id);
    if (previous == null) {
      if (!OrderStatus.PAID.matches(state)
          || !transitions.move(id, OrderStatus.PAID, OrderStatus.REFUNDING, "申请整单退款", number)) {
        return null;
      }
      refunds.create(id, number, paymentNo, value.longValue());
    } else {
      // 原订单的退款编号和支付快照都必须一致。成功记录只回显，失败记录保留供人工复核。
      if (!number.equals(previous.get("refund_no"))
          || !paymentNo.equals(previous.get("payment_no"))
          || value.longValue() != ((Number) previous.get("amount_cents")).longValue()) {
        return null;
      }
      if (OrderStatus.REFUNDED.matches(state) && "SUCCESS".equals(previous.get("state"))) {
        attempt = 0;
      } else if (OrderStatus.REFUNDING.matches(state) && refunds.retry(id) == 1) {
        attempt = ((Number) previous.get("attempts")).intValue() + 1;
      } else {
        return null;
      }
    }
    return new Request(id, paymentNo, number, value.longValue(), attempt, simulated);
  }

  private Result<?> finish(Request r, String outcome) {
    var order = payments.lockOrder(r.id());
    if (refunds.finish(r.id(), r.attempt(), outcome) != 1 || "UNKNOWN".equals(outcome)) {
      return Result.fail("退款结果待核实，请按原申请重试");
    }
    // 只有明确拒绝才能恢复使用权。写回订单失败时整个确认事务回滚，沿用退款单号重查。
    boolean ok = "SUCCESS".equals(outcome);
    if (!transitions.move(
        r.id(),
        OrderStatus.REFUNDING,
        ok ? OrderStatus.REFUNDED : OrderStatus.PAID,
        ok ? "原路退款成功" : "渠道拒绝退款",
        r.refund())) {
      throw new IllegalStateException("退款状态冲突");
    }
    // 渠道状态未知时不发送成功消息。写回状态和向原买家发消息共享事务。
    if (ok) {
      // 退款按成功时刻单独计数，不回删原付款记录。老订单缺少店铺快照时不能猜测归属。
      if (order.get("shop_id_snapshot") instanceof Number shop && shop.longValue() > 0) {
        activity.record(
            "REFUND",
            shop.longValue(),
            ((Number) order.get("user_id")).longValue(),
            r.id(),
            r.refund());
      }
      inbox.send(
          "REFUND", r.refund(), ((Number) order.get("user_id")).longValue(), 0, r.id(), r.id());
    }
    return ok ? Result.ok(r.refund()) : Result.fail("渠道拒绝退款，申请已留存");
  }
}
