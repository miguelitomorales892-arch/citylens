package com.citylens.agent.diagnosis;

import com.citylens.agent.diagnosis.Diagnosis.Candidate;
import com.citylens.agent.diagnosis.Diagnosis.Detail;
import com.citylens.entity.VoucherOrder;
import com.citylens.enums.OrderStatus;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 只解释已验证归属的本地证据。受理、建单与渠道付款互不替代。 */
final class OrderEvidence {
  private OrderEvidence() {}

  private static final String UNKNOWN_CHANNEL = "未确认渠道";
  private static final String CHECK = "扣款结果待核查，请保留凭据，请勿重复支付。";

  private record Conclusion(String text, boolean uncertain) {}

  private static String status(Integer code) {
    for (var status : OrderStatus.values()) {
      if (status.matches(code)) {
        return status.name();
      }
    }
    return "UNKNOWN";
  }

  private static String name(String status) {
    return switch (status) {
      case "UNPAID" -> "待支付";
      case "PAID" -> "可使用";
      case "USED" -> "已核销";
      case "CANCELLED" -> "已关闭（已取消）";
      case "REFUNDING" -> "退款中";
      case "REFUNDED" -> "已退款";
      default -> "状态待确认";
    };
  }

  private static Long amount(VoucherOrder order) {
    // 原订单详情的展示价在旧单缺快照时可能回退为现价。这里不读取展示价。
    Long cents = order.getPayValueSnapshot();
    return cents != null && cents >= 0 && cents <= 9_007_199_254_740_991L ? cents : null;
  }

  static Candidate candidate(VoucherOrder order) {
    String id = order.getId().toString();
    Long cents = amount(order);
    String price = cents == null ? "快照金额未知" : "快照 " + BigDecimal.valueOf(cents, 2) + " 元";
    return new Candidate(
        "order", id, "订单 " + id + " · " + name(status(order.getStatus())) + " · " + price);
  }

  private static String admissionText(String admission) {
    return switch (admission) {
      case "PROCESSING" -> "抢券已受理，仍在处理中，请勿重复提交。";
      case "SUCCESS" -> "抢券受理记录显示建单成功。";
      case "FAILED" -> "本次抢券已失败，库存返还情况需另行核实。";
      case "REVIEW" -> "请保留请求编号，等待人工核查，请勿重复提交。";
      case "NONE" -> "普通券无需抢券受理。";
      default -> "暂时无法核实抢券受理状态。";
    };
  }

  static Diagnosis pending(long id, long voucher, String admission) {
    boolean discrepancy = "SUCCESS".equals(admission) || "UNKNOWN".equals(admission);
    String note = discrepancy ? "未能核对对应订单，请保留编号。" : "本次未查到对应订单。";
    var detail =
        new Detail(
            "request",
            Long.toString(id),
            Long.toString(voucher),
            admission,
            discrepancy ? "UNKNOWN" : "NONE",
            "尚无本人订单可供核对扣款，请勿重复支付。",
            "暂无订单流水可核对。",
            null,
            UNKNOWN_CHANNEL,
            Long.toString(id));
    return new Diagnosis(
        discrepancy ? "partial" : "ok",
        admissionText(admission) + note + detail.payment(),
        List.of(),
        List.of(detail));
  }

  static Diagnosis explain(
      String kind,
      VoucherOrder order,
      String admission,
      boolean hasReceipt,
      List<?> ledger,
      Map<String, Object> channel) {
    String id = order.getId().toString();
    Long cents = amount(order);
    String state = status(order.getStatus());
    String environment = environment(channel);
    Conclusion payment = payment(order.getId(), state, cents, channel, environment);
    Conclusion history = history(ledger, state);
    boolean conflict = !("NONE".equals(admission) || "SUCCESS".equals(admission));
    String note = conflict ? "受理与订单记录还需核对。" : admissionText(admission);
    var detail =
        new Detail(
            kind,
            id,
            order.getVoucherId().toString(),
            admission,
            state,
            payment.text(),
            history.text(),
            cents,
            environment,
            hasReceipt ? id : null);
    String result = conflict || history.uncertain() || payment.uncertain() ? "partial" : "ok";
    return new Diagnosis(
        result, note + "本地订单" + name(state) + "。" + payment.text(), List.of(), List.of(detail));
  }

  private static Conclusion history(List<?> ledger, String current) {
    if (ledger.isEmpty()) {
      return new Conclusion("未查到状态流水，不推测操作时间。", true);
    }
    // 流水按主键正序。只展示最新状态，避免输出业务引用、内部原因或任意文本。
    if (!(ledger.getLast() instanceof Map<?, ?> last)
        || !(last.get("to_status") instanceof Number code)
        || "UNKNOWN".equals(current)
        || !current.equals(status(code.intValue()))) {
      return new Conclusion("状态流水与订单需重新核对。", true);
    }
    return new Conclusion("查到 " + ledger.size() + " 条状态流水，最近一条为" + name(current) + "。", false);
  }

  private static String environment(Map<String, Object> channel) {
    if (channel != null) {
      if ("MOCK".equals(channel.get("channel"))) {
        return "模拟渠道";
      }
      if ("ALIPAY".equals(channel.get("channel"))) {
        return "支付宝沙箱";
      }
    }
    return UNKNOWN_CHANNEL;
  }

  private static Conclusion payment(
      long id, String state, Long cents, Map<String, Object> channel, String environment) {
    if (cents == null) {
      return new Conclusion("缺少订单金额快照，" + CHECK, true);
    }
    if (cents == 0 && channel == null && ("PAID".equals(state) || "USED".equals(state))) {
      return new Conclusion("免费券已领取，订单状态不代表扣款。", false);
    }
    if (channel == null) {
      return new Conclusion("未查到本地渠道付款凭据，" + CHECK, true);
    }
    if (cents == 0
        || !(channel.get("amount_cents") instanceof Number amount)
        || cents != amount.longValue()) {
      return new Conclusion("订单与付款金额不一致，" + CHECK, true);
    }
    boolean mock = "MOCK".equals(channel.get("channel"));
    String number = (mock ? "M" : "A") + id;
    if (UNKNOWN_CHANNEL.equals(environment)
        || !Objects.equals(id, channel.get("order_id"))
        || !number.equals(channel.get("payment_no"))
        || !"PAID".equals(channel.get("state"))
        || !(channel.get("channel_trade_no") instanceof String trade)
        || trade.isBlank()
        || (mock && !trade.equals("test-" + number))) {
      return new Conclusion("付款凭据不足或渠道状态待核查，" + CHECK, true);
    }
    String suffix =
        switch (state) {
          case "PAID" -> "订单可使用。";
          case "USED" -> "订单已核销。";
          case "REFUNDING" -> "订单退款中。";
          case "REFUNDED" -> "订单状态为已退款。";
          default -> null;
        };
    if (suffix == null) {
      return new Conclusion("订单与付款记录不一致，" + CHECK, true);
    }
    return new Conclusion(environment + "付款已入账，" + suffix + "仅供测试环境核对。", false);
  }
}
