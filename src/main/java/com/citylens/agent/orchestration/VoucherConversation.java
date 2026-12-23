package com.citylens.agent.orchestration;

import com.citylens.agent.tools.VoucherTools.Offer;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 受限的站内问法。模型不能提供身份、整单金额、券号或交易动作。 */
public final class VoucherConversation {
  private static final String INDEX = "([1-9]|1[0-9]|20|[一二三四五六七八九十]|十[一二三四五六七八九]|二十)";
  private static final Pattern SHOP =
      Pattern.compile("^(?:看看|查查|查一下|请问)?第" + INDEX + "家(?:店铺|店)?[，,、]?");
  private static final Pattern BUY =
      Pattern.compile("(?:请)?(?:帮我|我要|替我|给我)?(?:买|购买|抢|领|领取)第" + INDEX + "张(?:券|优惠券)?");
  private static final String PEOPLE = "(?:[一二三四五六七八九十两0-9]{1,2}个?人)";
  private static final String COMPARE = "(?:哪张|哪个)(?:优惠券|券)?(?:更省钱?|省钱|最省钱?|更?划算|更?合适|能用|便宜)";
  private static final Pattern BILL =
      Pattern.compile(
          "(?:有(?:优惠)?券吗[?？，,。])?"
              + PEOPLE
              + "?(?:整单(?:金额)?|总共|共计|一共|合计|总额|总价|消费|吃|花|账单)(?:为|是|约|改成)?"
              + "([0-9]{1,6}(?:[.][0-9]{1,2})?)(?:元|块钱?)?[，,]?(?:"
              + COMPARE
              + "|用什么券|这顿能用吗|怎么买券|怎么用券)?");
  private static final Pattern UNCERTAIN =
      Pattern.compile("(?:" + PEOPLE + "[，,]?[0-9].*|(?:整单|总共|一共|账单|总额|总价).*)");

  private VoucherConversation() {}

  public record Request(String mode, int shop, Long bill, int offer) {
    boolean personal() {
      return mode.equals("compare") || mode.equals("mine") || mode.equals("use");
    }

    @Override
    public String toString() {
      return "VoucherRequest[redacted]";
    }
  }

  // 只持久化当前整单金额、问法种类与选中编号。回查必须重新读券与本人记录。
  record Focus(String mode, Long bill, String selectedId) {
    @Override
    public String toString() {
      return "VoucherFocus[redacted]";
    }
  }

  record Answer(String status, String text, String bestId, Focus focus) {}

  private static int ordinal(String n) {
    if (Character.isDigit(n.charAt(0))) {
      return Integer.parseInt(n);
    }
    if (n.equals("二十")) {
      return 20;
    }
    String digits = "一二三四五六七八九十";
    return (n.length() == 1 ? 1 : 11) + digits.indexOf(n.charAt(n.length() - 1));
  }

  public static Request parse(String raw) {
    String text = raw.replace(" ", "").replace("　", "").replaceFirst("[？?！!。]$", "");
    Matcher prefix = SHOP.matcher(text);
    int shop = 0;
    if (prefix.find()) {
      shop = ordinal(prefix.group(1));
      text = text.substring(prefix.end());
    }
    Matcher buy = BUY.matcher(text);
    if (buy.matches()) {
      return new Request("buy", shop, null, ordinal(buy.group(1)));
    }
    Matcher total = BILL.matcher(text);
    if (total.matches()) {
      if (raw.matches(".*[0-9][ 　]+[0-9].*")) {
        return new Request("amount", shop, null, 0);
      }
      long cents = new BigDecimal(total.group(1)).movePointRight(2).longValueExact();
      return new Request(cents > 0 ? "compare" : "amount", shop, cents > 0 ? cents : null, 0);
    }
    if (UNCERTAIN.matcher(text).matches()) {
      return new Request("amount", shop, null, 0);
    }
    String mode =
        switch (text) {
          case "有券吗",
                  "有哪些券",
                  "有优惠券吗",
                  "有什么优惠券",
                  "查看优惠券",
                  "查券",
                  "看看优惠券",
                  "有哪些优惠券",
                  "看看有哪些券",
                  "这家有券吗",
                  "店里有券吗" ->
              "listed";
          case "现在能抢吗", "现在能抢券吗", "能抢吗", "现在可抢吗", "哪张能抢", "现在有哪些券能抢" -> "admission";
          case "我买过吗", "我有吗", "我有券吗", "我有优惠券吗", "我领了吗", "我已经领了吗", "我领过吗", "我持有吗", "我的券", "查一下我的券" ->
              "mine";
          case "这顿能用吗", "这顿可以用吗", "这顿能用哪些券", "能用吗", "当餐能用吗" -> "use";
          case "能把另一张叠加吗", "可以叠加吗", "能叠加吗", "能一起用吗", "可以一起用吗" -> "stack";
          case "比券", "比较优惠券", "比较一下", "怎么用券" -> "compare";
          default -> text.matches(COMPARE) ? "compare" : null;
        };
    return mode == null ? null : new Request(mode, shop, null, 0);
  }

  private static String yuan(long cents) {
    return BigDecimal.valueOf(cents, 2).toPlainString() + " 元";
  }

  static Answer explain(
      String mode, Long bill, List<Offer> offers, boolean incomplete, String target) {
    Focus focus = new Focus(mode, bill, target);
    if (mode.equals("buy")) {
      Offer chosen = offers.stream().filter(o -> o.id().equals(target)).findFirst().orElseThrow();
      return new Answer(
          "refused", "已定位到“" + chosen.title() + "”。助手不能代为交易，请到原门店页核对价格和资格后自行操作。", null, focus);
    }
    if (mode.equals("amount")) {
      return new Answer(
          "clarify", "请确认整单金额还是人均预算。整单请输入 0.01 到 999999.99 元，最多两位小数，例如“整单250元”。", null, focus);
    }
    if (offers.isEmpty()) {
      return incomplete
          ? new Answer("partial", "本次未能完整查券，请稍后重查。", null, focus)
          : new Answer(
              mode.equals("mine") ? "partial" : "empty", "当前没有查到在售券，不能据此判断历史购买记录。", null, focus);
    }
    String status = incomplete ? "partial" : "ok";
    String text;
    String best = null;
    switch (mode) {
      case "mine" -> {
        long held = offers.stream().filter(o -> "held".equals(o.ownership())).count();
        boolean uncertain =
            offers.stream()
                .anyMatch(
                    o -> "unknown".equals(o.ownership()) || "unconfirmed".equals(o.ownership()));
        if (uncertain) {
          status = "partial";
        }
        text = "按当前在售券核对本人券包和订单，确认持有 " + held + " 种。未查到持有证据不能证明从未购买或可以再次领取。";
      }
      case "admission" -> {
        long open =
            offers.stream()
                .filter(o -> "timed".equals(o.kind()) && "open".equals(o.admission()))
                .count();
        long unknown = offers.stream().filter(o -> "unknown".equals(o.admission())).count();
        if (unknown > 0) {
          status = "partial";
        }
        text =
            "已核实 "
                + open
                + " 张限时券当前入口开放，普通券单列。"
                + (unknown > 0 ? "另有 " + unknown + " 张暂时无法核实。" : "")
                + "个人资格和最终结果以原页面为准。";
      }
      case "stack" -> {
        boolean known = offers.stream().allMatch(o -> o.rulesVersion() != null);
        if (!known) {
          status = "partial";
        }
        text = known ? "已核实的规则限单张使用，不可叠加。" : "叠加规则不完整，只能比较单张券，请在门店页核实。";
      }
      case "use", "compare" -> {
        if (bill == null) {
          return new Answer("clarify", "请补充本次整单金额，例如“整单250元”。找店的人均预算会保留。", null, focus);
        }
        var ranked =
            offers.stream()
                .filter(o -> o.spendCents() != null)
                .sorted(Comparator.comparingLong(Offer::spendCents))
                .toList();
        if (offers.stream()
            .anyMatch(
                o -> "unknown".equals(o.applicability()) || "unknown".equals(o.ownership()))) {
          status = "partial";
        }
        text = "整单 " + yuan(bill) + "。";
        if (ranked.isEmpty()) {
          text += "目前没有可确定金额的单券方案，请对照下方规则和缺失条件。";
        } else {
          Offer winner = ranked.getFirst();
          if (winner.spendCents() < bill) {
            best = winner.id();
            text +=
                "在已核实的单券方案中，"
                    + winner.title()
                    + " 预计新增支出 "
                    + yuan(winner.spendCents())
                    + "，比不用券少付 "
                    + yuan(bill - winner.spendCents())
                    + "。";
            if (ranked.size() > 1) {
              text += "与下一方案相差 " + yuan(ranked.get(1).spendCents() - winner.spendCents()) + "。";
            }
          } else {
            text += "已核实的单券方案没有更低的新增支出。";
          }
          text += "已持有券不重复计购券成本，实际结算以原业务为准。";
        }
      }
      default -> text = "本次查到 " + offers.size() + " 张在售券。请区分在售、可抢、本人持有和实际适用条件。";
    }
    if (incomplete) {
      text += "部分信息未能核实。";
    }
    return new Answer(status, text, best, focus);
  }
}
