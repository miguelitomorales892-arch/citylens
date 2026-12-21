package com.citylens.service.impl;

import com.citylens.enums.OrderStatus;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.payment.SandboxClient;
import com.citylens.service.IChannelExpiryService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 渠道超时和未扣款的含义不同，只有明确可关闭的支付单才允许订单回收。 */
@Service
@RequiredArgsConstructor
public class ChannelExpiryServiceImpl implements IChannelExpiryService {
  private final ChannelPaymentMapper payments;
  private final SandboxClient sandbox;
  private final TransactionTemplate transactions;

  @Override
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public boolean mayClose(long orderId) {
    // 消息消费可能已经开启事务。暂时挂起外层事务，把渠道网络调用放在两次短事务之间，
    // 避免在等待查单、关单响应期间一直持有订单行锁，阻塞同时到达的支付回调。
    Map<String, Object> payment = payments.find(orderId);
    if (payment == null || "CLOSED".equals(payment.get("state"))) {
      // 没有发起渠道支付，或上次已关渠道但尚未提交本地关单。调用方仍需在订单锁下复核。
      return true;
    }
    String state = String.valueOf(payment.get("state"));
    if ("MOCK".equals(payment.get("channel"))) {
      // LOST 和 DELAY 都表示渠道已扣款，只是本地漏收或晚收通知。保留渠道流水供人工核对。
      // PENDING 和 REVIEW 不代表支付失败，不能仅凭到期时间把它们当成未支付。
      return switch (state) {
        case "FAILED" -> finish(orderId, payment, "CLOSED", null);
        case "LOST", "DELAY" -> finish(orderId, payment, "REVIEW", null);
        default -> false;
      };
    }
    if (!"ALIPAY".equals(payment.get("channel"))
        || !"PENDING".equals(state)
        || !(payment.get("payment_no") instanceof String number)
        || number.isBlank()
        || !Boolean.TRUE.equals(transactions.execute(tx -> matchesLocked(orderId, payment)))) {
      return false;
    }

    SandboxClient.Trade trade;
    boolean close;
    try {
      trade = sandbox.query(number);
      // 不能把另一笔支付的回包当成本单的结果。金额只和数据库中的分值比较，不经浮点换算。
      if (trade == null
          || !number.equals(trade.paymentNo())
          || trade.cents() != ((Number) payment.get("amount_cents")).longValue()
          || trade.tradeNo() == null
          || trade.tradeNo().isBlank()
          || (payment.get("channel_trade_no") != null
              && !trade.tradeNo().equals(payment.get("channel_trade_no")))) {
        return false;
      }
      // 等待买家支付时仍有被扣款的可能，要先由渠道确认关闭。已扣款则登记差异，
      // 不在这条超时路径补发券，也不能把它当作关单成功。
      switch (trade.status()) {
        case "TRADE_CLOSED" -> close = true;
        case "WAIT_BUYER_PAY" -> {
          if (!sandbox.close(number)) {
            return false;
          }
          close = true;
        }
        case "TRADE_SUCCESS", "TRADE_FINISHED" -> close = false;
        default -> {
          return false;
        }
      }
    } catch (RuntimeException unavailable) {
      // 本次渠道结果未知，保留原状态由后续扫描再次核对。不要记录带签名的响应报文。
      return false;
    }
    return finish(orderId, payment, close ? "CLOSED" : "REVIEW", trade.tradeNo());
  }

  private boolean finish(long orderId, Map<String, Object> before, String state, String tradeNo) {
    return Boolean.TRUE.equals(
        transactions.execute(
            tx -> {
              // 渠道返回前可能已由另一个回调入账。旧快照必须重新核对，不能覆盖新支付结果。
              if (!matchesLocked(orderId, before)) {
                return false;
              }
              int updated = payments.update(orderId, state, tradeNo);
              return updated == 1 && "CLOSED".equals(state);
            }));
  }

  private boolean matchesLocked(long orderId, Map<String, Object> before) {
    // 与支付入账采用相同的加锁顺序。由数据库判断是否到期，防止提前投递的消息关闭有效交易。
    Map<String, Object> order = payments.lockOrder(orderId);
    if (order == null
        || !(order.get("status") instanceof Number status)
        || !OrderStatus.UNPAID.matches(status.intValue())
        || !(order.get("due") instanceof Number due)
        || due.intValue() != 1
        || !(order.get("pay_value_snapshot") instanceof Number amount)
        || !(before.get("amount_cents") instanceof Number cents)
        || cents.longValue() <= 0
        || amount.longValue() != cents.longValue()) {
      return false;
    }
    // find 与 lock 共用同一 SQL 投影，比较整条快照，覆盖渠道、单号、金额、状态和更新时间。
    return before.equals(payments.lock(orderId));
  }
}
