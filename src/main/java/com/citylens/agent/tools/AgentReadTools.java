package com.citylens.agent.tools;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnReply.Card;
import com.citylens.dto.Result;
import com.citylens.entity.ShopType;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IShopTypeService;
import com.citylens.service.IVoucherOrderService;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 仅同步调用原有只读服务，不让模型决定参数、URL 或身份。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class AgentReadTools {
  private final IShopTypeService types;
  private final IVoucherOrderService orders;
  private final RateLimiter limits;
  private final AgentOrderQuota quota;
  private final MeterRegistry meters;
  private final Semaphore slots = new Semaphore(4);
  private final Semaphore orderSlots = new Semaphore(2);

  public AgentReadTools(
      IShopTypeService types,
      IVoucherOrderService orders,
      RateLimiter limits,
      AgentOrderQuota quota,
      MeterRegistry meters) {
    this.types = types;
    this.orders = orders;
    this.limits = limits;
    this.quota = quota;
    this.meters = meters;
  }

  public record Reading(String outcome, List<?> cards) {
    public Reading(String outcome) {
      this(outcome, List.of());
    }
  }

  public Reading read(String user, String kind, String orderId) {
    return switch (kind) {
      case "categories" -> guarded(user, this::categories);
      case "selected" -> orderRead(() -> readOne(user, orderId));
      case "order_options" -> orderRead(() -> orderOptions(user));
      default -> new Reading(kind);
    };
  }

  /** 选择器只展示本人第一页的编号和标题。回查重新读取，不存储订单快照。 */
  private Reading orderOptions(String user) {
    var buyer = UserHolder.getUser();
    if (buyer == null || buyer.getId() == null || !buyer.getId().toString().equals(user)) {
      throw new TurnFailure(401);
    }
    reserveOrderRead(user);
    Result<?> page = orders.queryMyOrders(1, false);
    if (!Boolean.TRUE.equals(page.getSuccess())
        || !(page.getData() instanceof List<?> rows)
        || rows.size() > 20) {
      return new Reading("unavailable");
    }
    List<Map<String, String>> cards = new ArrayList<>();
    for (var row : rows) {
      if (!(row instanceof Map<?, ?> item)
          || !(item.get("order_id") instanceof String id)
          || !id.matches("[1-9][0-9]{0,18}")) {
        return new Reading("unavailable");
      }
      String title = item.get("title") instanceof String value && !value.isBlank() ? value : "优惠券";
      cards.add(Map.of("order_id", id, "title", title));
    }
    return new Reading("order_options", List.copyOf(cards));
  }

  public <T> T guarded(String user, Supplier<T> lookup) {
    return shopRead(user, release -> lookup.get());
  }

  /** 只在当前线程同步读取。进入笔记核验前即可交还名额，异常或提前返回也只归还一次。 */
  public <T> T shopRead(String user, Function<Runnable, T> lookup) {
    try (var slot = new Slot(slots, AgentLimit.SHOP_CONCURRENCY)) {
      if (!limits.allow("agent:tool:" + user, 6, 1000)) {
        throw AgentLimit.TOOL_USER.reject(meters);
      }
      if (!limits.allow("agent:public-global", 36, 1000)) {
        throw AgentLimit.PUBLIC_GLOBAL.reject(meters);
      }
      reserveTool();
      return lookup.apply(slot::close);
    }
  }

  public <T> T orderRead(Supplier<T> lookup) {
    try (var slot = new Slot(orderSlots, AgentLimit.ORDER_CONCURRENCY)) {
      reserveTool();
      return lookup.get();
    }
  }

  private void reserveTool() {
    if (!limits.allow("agent:tool-global", 48, 1000)) {
      throw AgentLimit.TOOL_GLOBAL.reject(meters);
    }
  }

  /** 持券查询位于门店工具内部，已扣工具全局额度，仅复用查单并发槽及本人读取额度。 */
  public <T> T voucherRead(String user, Supplier<T> lookup) {
    try (var slot = new Slot(orderSlots, AgentLimit.ORDER_CONCURRENCY)) {
      reserveVoucherRead(user);
      return lookup.get();
    }
  }

  private final class Slot implements AutoCloseable {
    private final Semaphore permits;
    private boolean released;

    Slot(Semaphore permits, AgentLimit reason) {
      if (!permits.tryAcquire()) {
        throw reason.reject(meters);
      }
      this.permits = permits;
    }

    @Override
    public void close() {
      if (!released) {
        released = true;
        permits.release();
      }
    }
  }

  private Reading readOne(String user, String orderId) {
    reserveOrderRead(user);
    // 仅核实所选记录归属。不传出订单快照，不主动查支付渠道。
    Result<?> order = orders.queryMyOrder(Long.parseLong(orderId));
    return new Reading(Boolean.TRUE.equals(order.getSuccess()) ? "selected" : "denied");
  }

  public void reserveOrderRead(String user) {
    quota.reserve(user, 1, true);
  }

  /** 券包与本人订单分别计入原查单窗口，读取前同时检查两份额度。 */
  public void reserveVoucherRead(String user) {
    quota.reserve(user, 2, true);
  }

  /** 一轮工具内新增的订单、流水、渠道或预约只读查询，仍分别计入原查单窗口。 */
  public void reserveSharedRead(String user) {
    quota.reserve(user, 1, false);
  }

  private Reading categories() {
    Result<?> result = types.queryTypeList();
    if (!Boolean.TRUE.equals(result.getSuccess()) || !(result.getData() instanceof List<?> items)) {
      return new Reading("unavailable");
    }
    List<Card> cards = new ArrayList<>();
    for (Object item : items) {
      if (!(item instanceof ShopType type)
          || type.getId() == null
          || type.getId() <= 0
          || type.getName() == null
          || type.getName().isBlank()) {
        return new Reading("unavailable");
      }
      cards.add(new Card(type.getId().toString(), type.getName()));
    }
    return new Reading("categories", List.copyOf(cards));
  }
}
