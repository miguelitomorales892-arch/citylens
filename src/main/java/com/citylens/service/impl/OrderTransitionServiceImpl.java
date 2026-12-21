package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.enums.OrderStatus;
import com.citylens.mapper.OrderTransitionMapper;
import com.citylens.service.IOrderTransitionService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 支付资格和券的使用状态共用作者的状态码，秒杀预约状态仍独立保存。 */
@Service
public class OrderTransitionServiceImpl implements IOrderTransitionService {
  private final OrderTransitionMapper changes;

  public OrderTransitionServiceImpl(OrderTransitionMapper changes) {
    this.changes = changes;
  }

  private static void validate(OrderStatus from, OrderStatus to, String reason, String reference) {
    // 免费券创建时直接可用。退款明确失败才能恢复为可用，结果未知应留在退款中。
    boolean legal =
        (from == null && (to == OrderStatus.UNPAID || to == OrderStatus.PAID))
            || (from == OrderStatus.UNPAID
                && (to == OrderStatus.PAID || to == OrderStatus.CANCELLED))
            || (from == OrderStatus.PAID && (to == OrderStatus.USED || to == OrderStatus.REFUNDING))
            || (from == OrderStatus.REFUNDING
                && (to == OrderStatus.REFUNDED || to == OrderStatus.PAID));
    if (!legal || reason == null || reason.isBlank() || reference == null || reference.isBlank()) {
      throw new IllegalArgumentException("订单状态变更或业务凭据无效");
    }
  }

  @Override
  @Transactional
  public boolean move(
      long orderId, OrderStatus from, OrderStatus to, String reason, String reference) {
    validate(from, to, reason, reference);
    if (from == null) {
      throw new IllegalArgumentException("创建订单必须经过原下单事务");
    }
    // 先加订单行锁，随后核对业务号和前置状态，两个不同请求不能同时核销和退款。
    if (!from.matches(changes.lock(orderId))
        || changes.applied(orderId, to.getCode(), reference) > 0) {
      return false;
    }
    if (changes.advance(orderId, from.getCode(), to.getCode()) != 1) {
      return false;
    }
    record(orderId, from, to, reason, reference);
    return true;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void record(
      long orderId, OrderStatus from, OrderStatus to, String reason, String reference) {
    // 流水写入失败就回滚业务，不允许订单已生效却缺少审计记录。
    validate(from, to, reason, reference);
    if (changes.append(
            orderId, from == null ? null : from.getCode(), to.getCode(), reason, reference)
        != 1) {
      throw new IllegalStateException("订单状态流水保存失败");
    }
  }

  @Override
  public Result<?> history(long orderId, long userId) {
    // 历史订单没有可靠的迁移前流水，保留空列表，不用当前状态伪造操作时间。
    return Result.ok(changes.owned(orderId, userId));
  }
}
