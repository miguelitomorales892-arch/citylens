package com.citylens.service.impl;

import com.citylens.enums.OrderStatus;
import com.citylens.enums.VoucherType;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.mapper.VoucherOrderMapper;
import com.citylens.service.IBusinessOutboxService;
import com.citylens.service.IChannelExpiryService;
import com.citylens.service.IOrderLifecycleService;
import com.citylens.service.IOrderTransitionService;
import jakarta.annotation.Resource;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

// Boot 4 使用 jakarta.annotation.Resource 注入 VoucherOrderMapper，保留原有按名称优先的装配规则。
@Service
public class OrderLifecycleServiceImpl implements IOrderLifecycleService {

  @Resource
  private VoucherOrderMapper voucherOrderMapper;

  @Resource
  private IOrderTransitionService transitions;

  @Resource
  private ChannelPaymentMapper payments;

  @Resource
  private IChannelExpiryService expiry;

  private final IBusinessOutboxService outbox;
  private final TransactionTemplate transactions;

  @Value("${citylens.reliability.order-timeout-minutes:30}")
  private int timeoutMinutes;

  public OrderLifecycleServiceImpl(
      IBusinessOutboxService outbox, TransactionTemplate transactions) {
    this.outbox = outbox;
    this.transactions = transactions;
  }

  /**
   * 在订单创建事务内初始化截止时间，并登记创建事件及延迟关单事件。
   *
   * <p>登记成功不代表已发送消息；Relay 会在业务提交后投递，回滚时事件也一起回滚。
   */
  @Override
  public void registerOrderCreatedEventAndDeadline(long orderId) {
    requireTransaction();
    if (timeoutMinutes < 1 || timeoutMinutes > 1440) {
      throw new IllegalStateException("订单超时必须在 1～1440 分钟之间");
    }
    voucherOrderMapper.initializeDeadline(timeoutMinutes, orderId);
    Map<String, Object> row = voucherOrderMapper.selectDeadline(orderId);
    Long userId = ((Number) row.get("user_id")).longValue();
    if (row.get("expire_at") != null) {
      outbox.appendOrderExpirationEvent(orderId, userId, (Timestamp) row.get("expire_at"));
    }
    // 复用同一次订单读取，创建量与是否需要超时关闭无关。只有支付确认路径才能另发 ORDER_PAID。
    outbox.appendBusinessEvent("ORDER_CREATED", orderId, userId);
  }

  @Override
  public void registerOrderPaidEvent(long orderId, long userId) {
    requireTransaction();
    outbox.appendBusinessEvent("ORDER_PAID", orderId, userId);
  }

  @Override
  public void registerOrderClosedEvent(long orderId, long userId) {
    requireTransaction();
    outbox.appendBusinessEvent("ORDER_CLOSED", orderId, userId);
  }

  /**
   * 保留原接口名，普通付费券和付费秒杀券都必须检查渠道与截止时间。
   *
   * <p>提前到达的消息只重新登记截止事件；支付或关闭已经完成时不再产生重复关闭事件。
   */
  @Override
  public boolean closeExpiredOrdinaryOrder(long orderId) {
    // 第一次检查不持有订单行锁。只有到期才向支付渠道确认，超时或待复核留给后续处理。
    if (voucherOrderMapper.due(orderId) && !expiry.mayClose(orderId)) {
      return false;
    }
    return Boolean.TRUE.equals(
        transactions.execute(
            tx -> {
              List<Map<String, Object>> rows =
                  voucherOrderMapper.selectExpiryStateForUpdate(orderId);
              if (rows.isEmpty()) {
                return false;
              }
              Map<String, Object> row = rows.get(0);
              if (!OrderStatus.UNPAID.matches(((Number) row.get("status")).intValue())
                  || row.get("voucher_type_snapshot") == null
                  || !List.of(VoucherType.ORDINARY.getCode(), VoucherType.SECKILL.getCode())
                      .contains(((Number) row.get("voucher_type_snapshot")).intValue())) {
                return false;
              }
              if (row.get("expire_at") == null) {
                throw new IllegalStateException("待付款订单缺少截止时间");
              }
              long userId = ((Number) row.get("user_id")).longValue();
              if (((Number) row.get("due")).intValue() == 0) {
                outbox.appendOrderExpirationEvent(
                    orderId, userId, (Timestamp) row.get("expire_at"));
                return false;
              }
              // 查单期间可能出现新支付或成功回调。按订单、支付单的固定顺序再锁一次，
              // 只有没有渠道流水或渠道已确认关闭时才允许本地关单。
              Map<String, Object> payment = payments.lock(orderId);
              if (payment != null && !"CLOSED".equals(payment.get("state"))) {
                return false;
              }
              if (voucherOrderMapper.closeExpiredOrder(orderId) == 0) {
                return false;
              }
              // 延迟消息和定时扫描可能同时发现过期订单。仅实际关闭订单的一方记录流水，
              // 并与关闭事件在同一事务提交，避免重投时重复登记或误记成用户主动取消。
              transitions.record(
                  orderId,
                  OrderStatus.UNPAID,
                  OrderStatus.CANCELLED,
                  "订单超过支付期限，渠道核对后关闭",
                  "expire:" + orderId);
              registerOrderClosedEvent(orderId, userId);
              return true;
            }));
  }

  private static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("订单状态与事件必须同事务提交");
    }
  }

  @Override
  public void expireOverdueOrders() {
    for (Long orderId : voucherOrderMapper.selectExpiredOrdinaryOrders()) {
      closeExpiredOrdinaryOrder(orderId);
    }
  }
}
