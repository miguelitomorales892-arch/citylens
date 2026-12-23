package com.citylens.agent.diagnosis;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 本人查询只接收业务编号。会话仅保留受限引用，重放和追问时重新核实归属和业务事实。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class OrderConversation {
  private static final String NUMBER = "([1-9][0-9]{0,18})";
  private static final Pattern SINGLE =
      Pattern.compile(
          "(?:帮我)?(?:查|查查|查一下|查询|查看|看看|核对)?(?:我的)?"
              + "(订单|回执|请求|受理|活动券|优惠券|券)(?:编号|号|ID)?[：: ]*"
              + NUMBER
              + "(?:的?(?:进度|状态|扣款情况|扣款了吗|付款了吗))?");
  private static final Pattern PAIR =
      Pattern.compile("(?:核对)?回执[：: ]*" + NUMBER + " *(?:和|与|、|,|，) *(?:回执 *)?" + NUMBER);
  private static final Pattern FOLLOW =
      Pattern.compile(
          "(?:刚才|刚刚|这笔|这次|我|到底|现在|是否|已经|请问|我的|这个|之前|这张券|订单|这笔订单){0,3}"
              + "(?:扣款|扣钱|扣了钱|被扣款|支付|付款|抢到|抢券成功|领到|下单|建单|创建订单|退款|退款成功|核销|取消|成功|到账|买过)"
              + "(?:成功|完成)?(?:了|过|了吗|吗|没有|了没有|了么|呢)?");
  private final OrderDiagnosis orders;

  public OrderConversation(OrderDiagnosis orders) {
    this.orders = orders;
  }

  public static String target(TurnRequest input, String prior) {
    return switch (input.operation()) {
      case "diagnose_order" -> "order:" + input.argument();
      case "diagnose_request" -> "request:" + input.argument();
      case "diagnose_voucher" -> "voucher:" + input.argument();
      case "compare_requests" -> "pair:" + input.argument();
      case "recent_orders" -> "recent:";
      case "message" -> question(input.message(), prior);
      default -> null;
    };
  }

  static String question(String raw, String prior) {
    String text = raw.strip().replaceFirst("[?？。!！]$", "");
    // 保留第四阶段的券卡、名单版本与整单金额核验。
    if (text.equals("我买过吗")) {
      return prior != null
              && (prior.startsWith("order:")
                  || prior.startsWith("request:")
                  || prior.matches(NUMBER))
          ? (prior.matches(NUMBER) ? "order:" + prior : prior)
          : null;
    }
    Matcher pair = PAIR.matcher(text);
    Matcher subject = SINGLE.matcher(text);
    try {
      if (pair.matches()) {
        return "pair:" + Long.parseLong(pair.group(1)) + ":" + Long.parseLong(pair.group(2));
      }
      if (subject.matches()) {
        String kind =
            switch (subject.group(1)) {
              case "回执", "请求", "受理" -> "request";
              case "订单" -> "order";
              default -> "voucher";
            };
        return kind + ":" + Long.parseLong(subject.group(2));
      }
    } catch (NumberFormatException overflow) {
      return null;
    }
    String phrase = text.replaceAll("[，,、。？?！! 　]", "");
    if (phrase.matches(
        "(?:帮我)?(?:查查|查一下|查看|看看|查询)?(?:我的|本人)?(?:近期|最近)?(?:订单|订单列表|抢券记录|受理记录|付款记录|支付记录)")) {
      return "recent:";
    }
    boolean follow =
        switch (phrase) {
          case "订单列表里找不到抢到了吗",
                  "点两次抢券拿到了两张吗",
                  "免费领的券显示已支付",
                  "卡住了要不要重试",
                  "之前取消过后来又领到了吗",
                  "怎么状态又变成处理中",
                  "刚才网络断了点过两次",
                  "不记得哪张券",
                  "这是免费券吗",
                  "刚才点了两次抢券退出页面后找不到订单扣钱了吗",
                  "帮我看这笔受理进度",
                  "订单状态",
                  "订单进度",
                  "受理进度",
                  "抢券进度",
                  "支付状态",
                  "查询进度",
                  "退款进度",
                  "扣了多少钱",
                  "扣了几次钱",
                  "扣了两次吗",
                  "订单在哪里",
                  "为什么没有订单",
                  "付款成功了吗",
                  "刷新进度",
                  "刚才的订单",
                  "我的券到账了吗",
                  "订单怎么了" ->
              true;
          default -> FOLLOW.matcher(phrase).matches();
        };
    if (!follow) {
      return null;
    }
    if (prior == null || prior.isEmpty()) {
      return "recent:";
    }
    // 兼容仅验证订单归属的 select_order 动作。
    return prior.matches(NUMBER) ? "order:" + prior : prior;
  }

  public Diagnosis read(String user, String target) {
    String[] fields = target.split(":", -1);
    if ("choose:".equals(target)) {
      return new Diagnosis("clarify", "无法唯一确定是哪张券。请选择本人记录或输入活动券号、回执号。", List.of(), List.of());
    }
    if (fields.length == 3 && fields[0].equals("pair")) {
      Diagnosis first = orders.diagnose(user, "request", fields[1]);
      boolean same = fields[1].equals(fields[2]);
      Diagnosis second = same ? first : orders.diagnose(user, "request", fields[2]);
      if (first.records().size() != 1 || second.records().size() != 1) {
        throw new TurnFailure(404);
      }
      var records = new ArrayList<>(first.records());
      if (!same) {
        records.addAll(second.records());
      }
      String scope = same ? "你提交的两份回执编号相同，只能核实一笔记录。" : "两份回执的编号不同，请分别核对受理、订单和付款记录。";
      return new Diagnosis(
          first.status().equals("ok") && second.status().equals("ok") ? "ok" : "partial",
          scope + "仅凭编号不能还原点击次数。",
          List.of(),
          List.copyOf(records));
    }
    if (fields.length != 2) {
      throw new TurnFailure(409);
    }
    return orders.diagnose(user, fields[0], fields[1]);
  }

  public static String pin(String target, Diagnosis result) {
    // 选定后即使同券重领或最近列表变化，原回执也不能无声地改查另一笔。
    if (result.records().size() == 1 && !target.startsWith("pair:")) {
      var row = result.records().getFirst();
      return row.kind() + ":" + row.id();
    }
    return target;
  }
}
