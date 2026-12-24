package com.citylens.agent.tools;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.citylens.agent.checkout.CheckoutPolicy;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.tools.VoucherRules.Admission;
import com.citylens.agent.tools.VoucherRules.Usage;
import com.citylens.dto.Result;
import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import com.citylens.enums.OrderStatus;
import com.citylens.service.IVoucherOrderService;
import com.citylens.service.IVoucherService;
import com.citylens.utils.UserHolder;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Java 只读工具。由调用方在已验证的对话、查单限额与工具并发保护下同步调用。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class VoucherTools {
  private final IVoucherService vouchers;
  private final IVoucherOrderService orders;
  private final Clock clock;
  private final CheckoutPolicy checkout;
  private static final long MAX_CENTS = 9_007_199_254_740_991L;
  private static final int MAX_PRIVATE_VOUCHERS = 20;

  @Autowired
  VoucherTools(IVoucherService vouchers, IVoucherOrderService orders, CheckoutPolicy checkout) {
    this(vouchers, orders, Clock.systemDefaultZone(), checkout);
  }

  public VoucherTools(IVoucherService vouchers, IVoucherOrderService orders) {
    this(vouchers, orders, Clock.systemDefaultZone());
  }

  public VoucherTools(IVoucherService vouchers, IVoucherOrderService orders, Clock clock) {
    this(vouchers, orders, clock, null);
  }

  private VoucherTools(
      IVoucherService vouchers, IVoucherOrderService orders, Clock clock, CheckoutPolicy checkout) {
    this.checkout = checkout;
    this.vouchers = vouchers;
    this.orders = orders;
    this.clock = clock;
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Offer(
      String id,
      String shopId,
      String title,
      String rules,
      String kind,
      Long payCents,
      Long faceCents,
      String admission,
      String admissionReason,
      String applicability,
      String useReason,
      String ownership,
      Long historicalCents,
      Long topUpCents,
      Long spendCents,
      Long savingCents,
      String rulesVersion,
      Instant asOf,
      Boolean checkoutEnabled,
      String subTitle,
      @JsonIgnore String checkoutVersion) {
    public Offer(
        String id,
        String shopId,
        String title,
        String rules,
        String kind,
        Long payCents,
        Long faceCents,
        String admission,
        String admissionReason,
        String applicability,
        String useReason,
        String ownership,
        Long historicalCents,
        Long topUpCents,
        Long spendCents,
        Long savingCents,
        String rulesVersion,
        Instant asOf) {
      this(
          id,
          shopId,
          title,
          rules,
          kind,
          payCents,
          faceCents,
          admission,
          admissionReason,
          applicability,
          useReason,
          ownership,
          historicalCents,
          topUpCents,
          spendCents,
          savingCents,
          rulesVersion,
          asOf,
          null,
          null,
          null);
    }
  }

  public record Batch(Map<Long, List<Offer>> byShop, boolean incomplete) {
    public Batch {
      Map<Long, List<Offer>> copy = new LinkedHashMap<>();
      byShop.forEach((id, offers) -> copy.put(id, List.copyOf(offers)));
      byShop = Collections.unmodifiableMap(copy);
    }

    /** 在同次查询上比较同一整单，原名单用于当餐筛选的金额和卡片保持不变。 */
    public List<Offer> publicQuotes(long shopId, long bill) {
      if (incomplete || bill <= 0 || bill > MAX_CENTS) {
        return List.of();
      }
      return byShop.getOrDefault(shopId, List.of()).stream()
          .filter(
              o -> Long.toString(shopId).equals(o.shopId()) && "unchecked".equals(o.ownership()))
          .map(
              o -> {
                Usage use = VoucherRules.publicQuote(o, shopId, bill);
                return new Offer(
                    o.id(),
                    o.shopId(),
                    o.title(),
                    o.rules(),
                    o.kind(),
                    o.payCents(),
                    o.faceCents(),
                    o.admission(),
                    o.admissionReason(),
                    use.state(),
                    use.reason(),
                    "unchecked",
                    null,
                    use.topUp(),
                    use.spend(),
                    use.saving(),
                    use.version(),
                    o.asOf());
              })
          .toList();
    }

    /** 名单按原筛选金额和本批公开证据复核，单店追问的持券情况及新账单不改变筛选条件。 */
    public boolean applicable(long shopId, Long screenBill) {
      return screenBill != null
          && screenBill > 0
          && screenBill <= MAX_CENTS
          && byShop.getOrDefault(shopId, List.of()).stream()
              .anyMatch(o -> VoucherRules.applicable(o, shopId, screenBill));
    }
  }

  public Batch batch(String user, List<Long> shopIds, Long billCents, boolean mine) {
    if (mine && (shopIds == null || shopIds.size() != 1 || shopIds.getFirst() == null)) {
      throw new TurnFailure(400);
    }
    return batch(user, shopIds, billCents, mine ? shopIds.getFirst() : null);
  }

  /** 有个人查询时，只有当前选中的门店可以使用本人信息与本次账单。 */
  public Batch batch(String user, List<Long> shopIds, Long billCents, Long mineShopId) {
    if (shopIds == null
        || shopIds.size() > 20
        || shopIds.stream().anyMatch(id -> id == null || id <= 0)
        || (mineShopId != null && !shopIds.contains(mineShopId))
        || (billCents != null && (billCents <= 0 || billCents > MAX_CENTS))) {
      throw new TurnFailure(400);
    }
    Long buyer = mineShopId == null ? null : currentBuyer(user);
    Map<Long, List<Offer>> byShop = new LinkedHashMap<>();
    shopIds.forEach(id -> byShop.put(id, new ArrayList<>()));
    if (byShop.isEmpty()) {
      return new Batch(byShop, false);
    }

    Instant start = clock.instant();
    List<Voucher> rows;
    try {
      Result<List<Voucher>> result = vouchers.queryVoucherBatch(List.copyOf(byShop.keySet()));
      if (!Boolean.TRUE.equals(result.getSuccess()) || result.getData() == null) {
        return new Batch(byShop, true);
      }
      rows = result.getData();
    } catch (RuntimeException unavailable) {
      return new Batch(byShop, true);
    }
    Instant asOf = clock.instant();
    boolean incomplete = false;
    // 无效行及重复编号无法安全关联门店或序号。保留其余独立证据。
    Map<Long, Voucher> valid = new LinkedHashMap<>();
    Set<Long> seen = new HashSet<>();
    for (Voucher row : rows) {
      if (row == null || row.getId() == null || row.getId() <= 0) {
        incomplete = true;
      } else if (!seen.add(row.getId())) {
        valid.remove(row.getId());
        incomplete = true;
      } else if (!byShop.containsKey(row.getShopId())
          || !Objects.equals(row.getStatus(), 1)
          || row.getTitle() == null
          || row.getTitle().isBlank()
          || row.getType() == null
          || (row.getType() != 0 && row.getType() != 1)
          || row.getPayValue() == null
          || row.getActualValue() == null
          || row.getPayValue() < 0
          || row.getActualValue() <= 0
          || row.getActualValue() > MAX_CENTS
          || row.getPayValue() > row.getActualValue()) {
        incomplete = true;
      } else {
        valid.put(row.getId(), row);
      }
    }

    List<Long> selected =
        valid.values().stream()
            .filter(v -> v.getShopId().equals(mineShopId))
            .map(Voucher::getId)
            .toList();
    Map<Long, Holding> personal = holdings(buyer, selected, valid);
    for (Voucher v : valid.values()) {
      boolean selectedShop = v.getShopId().equals(mineShopId);
      Holding holding = selectedShop ? personal.getOrDefault(v.getId(), UNKNOWN) : UNCHECKED;
      Long bill = mineShopId == null || selectedShop ? billCents : null;
      Admission gate = VoucherRules.admission(v, start, asOf, clock.getZone());
      Usage use = VoucherRules.usage(v, gate, holding.state(), holding.order(), bill, asOf);
      incomplete |= holding == UNKNOWN || v.getOrderable() == null;
      String checkoutVersion =
          checkout != null && checkout.visible(user, v.getPayValue()) && "open".equals(gate.state())
              ? VoucherRules.checkoutVersion(v, asOf, checkout.daily())
              : null;
      Offer offer =
          new Offer(
              v.getId().toString(),
              v.getShopId().toString(),
              v.getTitle(),
              v.getRules(),
              v.getType() == 0 ? "ordinary" : "timed",
              v.getPayValue(),
              v.getActualValue(),
              gate.state(),
              gate.reason(),
              use.state(),
              use.reason(),
              holding.state(),
              holding.historicalCents(),
              use.topUp(),
              use.spend(),
              use.saving(),
              use.version(),
              asOf,
              checkoutVersion != null ? Boolean.TRUE : null,
              checkoutVersion != null && checkout.daily() ? v.getSubTitle() : null,
              checkoutVersion);
      byShop.get(v.getShopId()).add(offer);
    }
    return new Batch(byShop, incomplete);
  }

  private static Long currentBuyer(String user) {
    var principal = UserHolder.getUser();
    if (principal == null
        || principal.getId() == null
        || principal.getId() <= 0
        || !principal.getId().toString().equals(user)) {
      throw new TurnFailure(401);
    }
    return principal.getId();
  }

  private static final Holding UNKNOWN = new Holding("unknown", null);
  private static final Holding UNCHECKED = new Holding("unchecked", null);
  private static final Holding UNCONFIRMED = new Holding("unconfirmed", null);

  private record Holding(String state, VoucherOrder order) {
    Long historicalCents() {
      // 原券包的 pay_cents 可能回退为现价，只采用已核实本人持有的订单价格快照。
      Long price = order == null ? null : order.getPayValueSnapshot();
      return price != null && price >= 0 && price <= MAX_CENTS ? price : null;
    }
  }

  private Map<Long, Holding> holdings(Long buyer, List<Long> ids, Map<Long, Voucher> valid) {
    if (ids.isEmpty() || ids.size() > MAX_PRIVATE_VOUCHERS) {
      return Map.of();
    }
    try {
      Result<?> wallet = orders.queryMyOrders(1, true);
      if (!Boolean.TRUE.equals(wallet.getSuccess())
          || !(wallet.getData() instanceof List<?> items)
          || wallet.getTotal() == null
          || wallet.getTotal() < items.size()) {
        return Map.of();
      }
      Map<Long, String> held = new HashMap<>();
      for (Object item : items) {
        if (!(item instanceof Map<?, ?> row)
            || !(row.get("voucher_id") instanceof Long id)
            || !Objects.equals(row.get("status"), OrderStatus.PAID.getCode())
            || !(row.get("order_id") instanceof String orderId)
            || held.put(id, orderId) != null) {
          return Map.of();
        }
      }
      // 即使只有一张券也要用订单号打破同秒取消重领的排序平局。一次查询限定本人及本店券号。
      List<VoucherOrder> evidence =
          orders.list(
              new QueryWrapper<VoucherOrder>()
                  .eq("user_id", buyer)
                  .in("voucher_id", ids)
                  .orderByDesc("create_time", "id")
                  .last("LIMIT 101"));
      if (evidence == null || evidence.size() > 100) {
        return Map.of();
      }
      Map<Long, VoucherOrder> latest = new HashMap<>();
      for (VoucherOrder order : evidence) {
        if (!buyer.equals(order.getUserId())
            || order.getId() == null
            || order.getId() <= 0
            || !ids.contains(order.getVoucherId())) {
          return Map.of();
        }
        latest.putIfAbsent(order.getVoucherId(), order);
      }
      Map<Long, Holding> result = new HashMap<>();
      for (Long id : ids) {
        result.put(
            id,
            verify(valid.get(id), latest.get(id), held.get(id), wallet.getTotal() > items.size()));
      }
      return result;
    } catch (RuntimeException unavailable) {
      return Map.of();
    }
  }

  private static Holding verify(
      Voucher voucher, VoucherOrder order, String heldOrderId, boolean walletTruncated) {
    if (order == null) {
      return heldOrderId == null ? UNCONFIRMED : UNKNOWN;
    }
    if (order.getShopIdSnapshot() != null
        && !order.getShopIdSnapshot().equals(voucher.getShopId())) {
      return UNKNOWN;
    }
    if (OrderStatus.PAID.matches(order.getStatus())) {
      // 一页之外的券仍可由按券查询的本人已领取记录证明，不能把它按新购价再算一次。
      if (!Objects.equals(heldOrderId, order.getId().toString())
          && !(heldOrderId == null && walletTruncated)) {
        return UNKNOWN;
      }
      return new Holding("held", order);
    }
    if (heldOrderId != null || order.getStatus() == null) {
      return UNKNOWN;
    }
    return switch (order.getStatus()) {
      case 1 -> new Holding("unpaid", null);
      case 3 -> new Holding("used", null);
      case 4 -> new Holding("cancelled", null);
      case 5 -> new Holding("refunding", null);
      case 6 -> new Holding("refunded", null);
      default -> UNKNOWN;
    };
  }
}
