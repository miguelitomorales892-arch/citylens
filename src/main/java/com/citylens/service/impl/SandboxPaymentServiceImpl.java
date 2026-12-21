package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.enums.OrderStatus;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.payment.SandboxClient;
import com.citylens.service.IPaymentPostingService;
import com.citylens.service.ISandboxPaymentService;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 把渠道网络调用和数据库短事务分开，等待渠道时不能一直占用订单行锁。 */
@Service
@RequiredArgsConstructor
public class SandboxPaymentServiceImpl implements ISandboxPaymentService {
  private static final Set<String> CONFIRMED = Set.of("TRADE_SUCCESS", "TRADE_FINISHED");
  private final SandboxClient client;
  private final ChannelPaymentMapper payments;
  private final IPaymentPostingService posting;
  private final TransactionTemplate transactions;

  @Value("${citylens.payment.sandbox-enabled:false}")
  private boolean sandbox;

  @Value("${citylens.payment.alipay.app-id:}")
  private String app;

  @Value("${citylens.payment.alipay.seller-id:}")
  private String seller;

  @Override
  public boolean enabled() {
    return sandbox && !app.isBlank() && !seller.isBlank();
  }

  private Map<String, Object> prepare(long id, long userId, boolean create) {
    return transactions.execute(
        tx -> {
          Map<String, Object> order = payments.lockOrder(id);
          if (order == null || ((Number) order.get("user_id")).longValue() != userId) {
            return null;
          }
          if (create) {
            // 同一订单只创建一个渠道支付单。只认建单时的快照，不接收页面上的金额。
            if (!OrderStatus.UNPAID.matches(((Number) order.get("status")).intValue())
                || ((Number) order.get("due")).intValue() != 0
                || !(order.get("pay_value_snapshot") instanceof Number cents)
                || cents.longValue() <= 0) {
              return null;
            }
            payments.create(id, "ALIPAY", "A" + id, cents.longValue());
          }
          Map<String, Object> row = payments.lock(id);
          if (row == null
              || !"ALIPAY".equals(row.get("channel"))
              || !("A" + id).equals(row.get("payment_no"))
              || create && !"PENDING".equals(row.get("state"))) {
            return null;
          }
          return row;
        });
  }

  @Override
  public Result<?> start(long orderId, long userId) {
    if (!enabled()) {
      return Result.fail("沙箱未启用");
    }
    Map<String, Object> row = prepare(orderId, userId, true);
    if (row == null) {
      return Result.fail("订单不可支付");
    }
    try {
      return Result.ok(client.page("A" + orderId, ((Number) row.get("amount_cents")).longValue()));
    } catch (RuntimeException unavailable) {
      // 不输出 SDK 异常原文，其中可能含已签名请求、配置或客户资料。
      return Result.fail("沙箱暂不可用，请检查配置");
    }
  }

  @Override
  public Result<?> query(long orderId, long userId) {
    if (!enabled() || prepare(orderId, userId, false) == null) {
      return Result.fail("没有可查询的沙箱支付单");
    }
    String number = "A" + orderId;
    try {
      SandboxClient.Trade trade = client.query(number);
      if (trade == null
          || !number.equals(trade.paymentNo())
          || !CONFIRMED.contains(trade.status())) {
        return Result.fail("渠道尚未确认付款");
      }
      return posting.settle(orderId, "ALIPAY", number, trade.tradeNo(), trade.cents());
    } catch (RuntimeException unavailable) {
      return Result.fail("查单结果待核对");
    }
  }

  @Override
  public String notifyPayment(Map<String, String> params) {
    if (!enabled() || params == null) {
      return "failure";
    }
    try {
      // SDK 验签可能移除签名字段，使用副本，业务字段始终取自同一份已验证的通知。
      // 只认可本应用、本收款方及付款完成状态，页面跳转不具备这些凭据。
      if (!client.verify(new HashMap<>(params))
          || !app.equals(params.get("app_id"))
          || !seller.equals(params.get("seller_id"))
          || !CONFIRMED.contains(params.get("trade_status"))) {
        return "failure";
      }
      String number = params.get("out_trade_no");
      String amount = params.get("total_amount");
      if (number == null
          || !number.matches("A[1-9][0-9]{0,18}")
          || amount == null
          || !amount.matches("[0-9]{1,16}([.][0-9]{1,2})?")) {
        return "failure";
      }
      long id = Long.parseLong(number.substring(1));
      long cents = new BigDecimal(amount).movePointRight(2).longValueExact();
      // 在事务代理返回后再答复成功。若渠道流水被其他单占用，唯一约束会让本次整体回滚。
      return Boolean.TRUE.equals(
              posting.settle(id, "ALIPAY", number, params.get("trade_no"), cents).getSuccess())
          ? "success"
          : "failure";
    } catch (RuntimeException invalid) {
      return "failure";
    }
  }
}
