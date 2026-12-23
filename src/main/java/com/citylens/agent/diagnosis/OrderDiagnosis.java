package com.citylens.agent.diagnosis;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.citylens.agent.diagnosis.Diagnosis.Candidate;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.dto.Result;
import com.citylens.entity.VoucherOrder;
import com.citylens.enums.ReservationState;
import com.citylens.enums.VoucherType;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.service.IInboxService;
import com.citylens.service.IOrderTransitionService;
import com.citylens.service.ISeckillService;
import com.citylens.service.IVoucherOrderService;
import com.citylens.utils.UserHolder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** 只读本人订单。所有入口包括重放都要经同一组身份、限额和归属检查。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
@MapperScan(basePackageClasses = ReservationLookup.class, annotationClass = Mapper.class)
@RequiredArgsConstructor
public class OrderDiagnosis {
  private final AgentReadTools tools;
  private final IVoucherOrderService orders;
  private final ISeckillService claims;
  private final IInboxService inbox;
  private final IOrderTransitionService transitions;
  private final ChannelPaymentMapper payments;
  private final StringRedisTemplate redis;
  private final ReservationLookup reservations;

  private record Receipt(long id, long voucher, String state) {}

  public Diagnosis diagnose(String user, String kind, String id) {
    var principal = UserHolder.getUser();
    if (principal == null
        || principal.getId() == null
        || principal.getId() <= 0
        || !principal.getId().toString().equals(user)) {
      throw new TurnFailure(401);
    }
    long buyer = principal.getId();
    return tools.orderRead(
        () -> {
          tools.reserveOrderRead(user);
          return switch (kind) {
            case "request" -> {
              Receipt receipt = receipt(buyer, identifier(id));
              if (receipt == null) {
                throw new TurnFailure(404);
              }
              tools.reserveSharedRead(user);
              yield detail(buyer, kind, receipt.id(), null, receipt);
            }
            case "order" -> detail(buyer, kind, identifier(id), null, null);
            case "voucher" -> locate(buyer, identifier(id));
            case "recent" -> locate(buyer, null);
            default -> throw new TurnFailure(400);
          };
        });
  }

  private Diagnosis locate(long buyer, Long voucher) {
    String user = Long.toString(buyer);
    Map<Long, Candidate> candidates = new LinkedHashMap<>();
    // 查询本人近期的一页。显式限制列，避开当前券价、标题和退款资格的额外补查。
    List<VoucherOrder> rows =
        orders.list(
            new QueryWrapper<VoucherOrder>()
                .select("id", "user_id", "voucher_id", "status", "pay_value_snapshot")
                .eq("user_id", buyer)
                .eq(voucher != null, "voucher_id", voucher)
                .orderByDesc("create_time", "id")
                .last("LIMIT 20"));
    for (VoucherOrder row : rows) {
      if (!Objects.equals(row.getUserId(), buyer)
          || row.getId() == null
          || row.getId() < 1
          || row.getVoucherId() == null
          || row.getVoucherId() < 1
          || (voucher != null && !voucher.equals(row.getVoucherId()))) {
        throw new TurnFailure(503);
      }
      candidates.put(row.getId(), OrderEvidence.candidate(row));
    }
    Receipt claim = null;
    if (voucher == null) {
      messages(buyer, "SECKILL", candidates);
      messages(buyer, "FAILED", candidates);
    } else {
      // 该映射仅提供线索。若已持久化，以活动唯一键命中的本人预约为准。
      Long hint = positive(redis.opsForHash().get("seckill:requests:" + voucher, user));
      tools.reserveSharedRead(user);
      Long active = reservations.active(voucher, buyer);
      Long target = active != null ? active : hint;
      if (target != null && !candidates.containsKey(target)) {
        tools.reserveSharedRead(user);
        Receipt found = receipt(buyer, target);
        if (found != null && voucher.equals(found.voucher())) {
          claim = found;
          candidates.put(target, requestCandidate(target));
        }
      }
    }
    if (candidates.isEmpty()) {
      String text =
          voucher == null
              ? "近期订单和可见消息中暂未找到记录。请选择活动券或提供回执，刚受理的请求可能尚未显示。"
              : "该券暂未查到本人订单或有效受理映射，不能排除早期失败记录。请提供回执或稍后核对。";
      return new Diagnosis("clarify", text, List.of(), List.of());
    }
    if (candidates.size() > 1) {
      return new Diagnosis(
          "clarify", "查到多条本人记录，请先选择要核对的一笔。仅展示近期可见记录。", List.copyOf(candidates.values()), List.of());
    }
    Candidate single = candidates.values().iterator().next();
    long id = Long.parseLong(single.id());
    if (single.kind().equals("request") && claim == null) {
      tools.reserveSharedRead(user);
      claim = receipt(buyer, id);
      if (claim == null) {
        throw new TurnFailure(404);
      }
    }
    tools.reserveSharedRead(user);
    return detail(buyer, single.kind(), id, voucher, claim);
  }

  private static Candidate requestCandidate(long id) {
    return new Candidate("request", Long.toString(id), "抢券回执 " + id);
  }

  private void messages(long buyer, String kind, Map<Long, Candidate> candidates) {
    // 仅取这两种通知各一页。原收件箱 EXISTS 已按收件人核对目标，失效目标不展示。
    var page = inbox.page(buyer, kind, 0L);
    if (!Boolean.TRUE.equals(page.getSuccess()) || page.getData() == null) {
      throw new TurnFailure(503);
    }
    for (var row : page.getData()) {
      if (!kind.equals(row.get("kind")) || !Objects.equals(positive(row.get("available")), 1L)) {
        continue;
      }
      Long id = positive(row.get("target_id"));
      if (id != null) {
        candidates.putIfAbsent(
            id,
            kind.equals("FAILED")
                ? requestCandidate(id)
                : new Candidate("order", id.toString(), "建单通知 " + id));
      }
    }
  }

  private Receipt receipt(long buyer, long id) {
    // 原服务优先查询本人持久预约，未命中才查指定 Redis 快照。只摘取允许的字段。
    Result<?> result = claims.queryReservationStatus(id, buyer);
    if (!Boolean.TRUE.equals(result.getSuccess())) {
      return null;
    }
    if (!(result.getData() instanceof Map<?, ?> info)
        || !Objects.equals(positive(info.get("order_id")), id)) {
      throw new TurnFailure(503);
    }
    Long voucher = positive(info.get("voucher_id"));
    if (voucher == null) {
      throw new TurnFailure(503);
    }
    String state = "UNKNOWN";
    for (var value : ReservationState.values()) {
      if (value.name().equals(info.get("state"))) {
        state = value.name();
      }
    }
    return new Receipt(id, voucher, state);
  }

  private Diagnosis detail(long buyer, String kind, long id, Long voucher, Receipt claim) {
    // 与原 queryMyOrder 共用订单实体读取和归属条件。不触碰其现价回填。
    String user = Long.toString(buyer);
    VoucherOrder order = orders.getById(id);
    if (order == null) {
      if (claim == null) {
        throw new TurnFailure(404);
      }
      return OrderEvidence.pending(id, claim.voucher(), claim.state());
    }
    if (!Objects.equals(order.getUserId(), buyer)
        || !Objects.equals(order.getId(), id)
        || order.getVoucherId() == null
        || order.getVoucherId() <= 0
        || (voucher != null && !voucher.equals(order.getVoucherId()))) {
      throw new TurnFailure(404);
    }
    boolean ordinary = VoucherType.ORDINARY.matches(order.getVoucherTypeSnapshot());
    if (!ordinary && claim == null) {
      tools.reserveSharedRead(user);
      claim = receipt(buyer, id);
    }
    if (claim != null && !Objects.equals(order.getVoucherId(), claim.voucher())) {
      throw new TurnFailure(404);
    }
    String state = claim != null ? claim.state() : ordinary ? "NONE" : "UNKNOWN";
    tools.reserveSharedRead(user);
    var history = transitions.history(id, buyer);
    if (!Boolean.TRUE.equals(history.getSuccess())
        || !(history.getData() instanceof List<?> ledger)) {
      throw new TurnFailure(503);
    }
    // 仅查本地支付单。主动查沙箱交易可能调用 settle，不能用于这里。
    tools.reserveSharedRead(user);
    return OrderEvidence.explain(kind, order, state, claim != null, ledger, payments.find(id));
  }

  private static long identifier(String raw) {
    Long id = positive(raw);
    if (id == null) {
      throw new TurnFailure(400);
    }
    return id;
  }

  private static Long positive(Object value) {
    if (value == null || !value.toString().matches("[1-9][0-9]{0,18}")) {
      return null;
    }
    try {
      return Long.valueOf(value.toString());
    } catch (NumberFormatException invalid) {
      return null;
    }
  }
}
