package com.citylens.agent.orchestration;

import com.citylens.agent.dto.TurnReply.Comparison;
import com.citylens.agent.dto.TurnReply.ComparisonRow;
import com.citylens.agent.notes.NoteReview;
import com.citylens.agent.notes.NoteReview.Evidence;
import com.citylens.agent.orchestration.TurnProgress.Sink;
import com.citylens.agent.orchestration.TurnProgress.Stage;
import com.citylens.agent.tools.ShopDiscovery.Item;
import com.citylens.agent.tools.VoucherTools.Batch;
import com.citylens.agent.tools.VoucherTools.Offer;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 只在本人已展示的本页内比较。复用原查询的门店与核券快照，不排序或改写原名单。 */
record ShopComparison(ComparisonRequest request, List<String> ids, State prior, String issue) {
  /** 会话只保存结构化意图和原文定位。回查重验门店、价格和引用权限。 */
  record State(ComparisonRequest request, NoteReview.References references) {}

  record Result(Comparison data, State state, String text, boolean partial) {}

  private static final String SHORT = "剩余时间不足，已保留核实过的门店。请重新选择对比。";
  private static final String CHOOSE = "请从当前页选择两到三家不同的店铺。";

  static ShopComparison prepare(
      ComparisonRequest fresh, State saved, List<String> page, boolean enabled, long deadline) {
    ComparisonRequest request = saved == null ? fresh : saved.request();
    if (request == null) {
      return null;
    }
    String issue = request.issue();
    List<Integer> positions = request.ordinals();
    if (!enabled) {
      issue = "门店对比已关闭，仍可查看本页门店和地图。";
    } else if (issue == null
        && (positions.size() < 2
            || positions.size() > 3
            || positions.stream().anyMatch(i -> i < 1 || i > page.size())
            || new HashSet<>(positions).size() != positions.size()
            || new HashSet<>(page).size() != page.size())) {
      issue = CHOOSE;
    } else if (shortOnTime(deadline)) {
      issue = SHORT;
    }
    List<String> ids =
        issue == null ? positions.stream().map(i -> page.get(i - 1)).toList() : List.of();
    return new ShopComparison(request, ids, saved, issue);
  }

  private static boolean shortOnTime(long deadline) {
    return deadline - System.nanoTime() < TimeUnit.MILLISECONDS.toNanos(100);
  }

  Long bill() {
    return issue == null ? request.billCents() : null;
  }

  List<Long> shopIds(List<Long> candidates) {
    List<Long> selected = ids.stream().map(Long::valueOf).toList();
    return candidates.containsAll(selected) ? selected : List.of();
  }

  private Result blocked(String reason) {
    // 不让关闭时或预算不足时的请求，在配置改变后的补查中突然执行。
    return new Result(null, new State(ComparisonRequest.clarify(reason), null), reason, true);
  }

  Result evaluate(
      List<Item> page,
      Batch batch,
      NoteReview notes,
      Map<String, String> prefs,
      String originalPeriod,
      String requestId,
      long deadline,
      Sink sink) {
    if (issue != null || shortOnTime(deadline)) {
      return blocked(issue != null ? issue : SHORT);
    }
    var selected = request.ordinals().stream().map(i -> page.get(i - 1)).toList();
    if (!selected.stream().map(Item::id).toList().equals(ids)) {
      return blocked(CHOOSE);
    }
    for (Item item : selected) {
      if (page.stream().filter(other -> item.name().strip().equals(other.name().strip())).count()
          > 1) {
        return blocked("本页有同名门店，请先核对地址，缩小范围后重新选择。");
      }
    }
    String period = commonPeriod(originalPeriod, request.period());
    if ("quiet".equals(request.feature()) && period == null) {
      return blocked("要比较的安静时段与原到店时间不一致或无法确认。请先调整时间，再选店对比。");
    }
    var review = evidence(notes, prefs, period, requestId, deadline, selected, sink);
    List<ComparisonRow> rows = new ArrayList<>();
    for (int i = 0; i < selected.size(); i++) {
      var item = selected.get(i);
      Long estimate = estimate(item.avgPrice(), request.people());
      List<Offer> offers =
          bill() == null ? List.of() : batch.publicQuotes(Long.parseLong(item.id()), bill());
      Offer offer =
          bill() == null || batch.incomplete()
              ? null
              : offers.stream()
                  .filter(o -> verified(o, item.id(), bill()))
                  .min(Comparator.comparingLong(Offer::spendCents).thenComparing(Offer::id))
                  .orElse(null);
      String discount =
          request.discounts() ? explainOffer(offers, offer, batch.incomplete()) : null;
      List<Evidence> proof = review == null ? null : review.byShop().get(item.id());
      rows.add(
          new ComparisonRow(
              item.id(), request.ordinals().get(i), estimate, offer, discount, proof));
    }
    String summary = summary(selected, rows, prefs);
    var data =
        new Comparison(
            summary,
            request.people(),
            bill(),
            List.copyOf(rows),
            review == null ? null : review.coverage());
    var state = new State(request, review == null ? null : review.references());
    boolean partial =
        review != null && (review.pending() || review.coverage().degraded())
            || request.discounts() && rows.stream().anyMatch(r -> r.offer() == null)
            || "distance".equals(request.priority())
                && selected.stream().anyMatch(i -> i.distance() == null)
            || request.people() != null && rows.stream().anyMatch(r -> r.estimatedCents() == null);
    return new Result(data, state, summary, partial);
  }

  /** 保留原日期和餐次，不能将工作日的要求放宽到整个周末。 */
  static String commonPeriod(String original, String requested) {
    if ("不限时段".equals(requested) || original.contains(requested)) {
      return original;
    }
    if ("不限时段".equals(original) || requested.contains(original)) {
      return requested;
    }
    if ("时段待核验".equals(original)) {
      return null;
    }
    boolean oldDay = original.equals("工作日") || original.equals("周末");
    boolean newDay = requested.equals("工作日") || requested.equals("周末");
    List<String> slots = List.of("午餐", "下午", "晚餐");
    if (oldDay && slots.contains(requested)) {
      return original + requested;
    }
    if (newDay && slots.contains(original)) {
      return requested + original;
    }
    return null;
  }

  private NoteReview.Result evidence(
      NoteReview notes,
      Map<String, String> prefs,
      String period,
      String requestId,
      long deadline,
      List<Item> selected,
      Sink sink) {
    if (request.feature() == null && prefs.isEmpty()) {
      return null;
    }
    // 无论原名单怎样筛选，本轮对照都只补证据，不能因排序或缺证换掉用户点选的店。
    Map<String, String> topics = new HashMap<>();
    if (request.feature() != null) {
      topics.put(request.feature(), "prefer");
    } else {
      prefs.keySet().forEach(k -> topics.put(k, "prefer"));
    }
    sink.publish(Stage.CHECKING_NOTES, selected.size());
    return notes.check(
        new NoteReview.Query(
            requestId,
            deadline,
            selected,
            topics,
            period,
            null,
            0,
            selected.size(),
            null,
            prior != null,
            prior == null ? null : prior.references()));
  }

  private static Long estimate(Long price, Integer people) {
    if (price == null
        || people == null
        || price < 0
        || price > 9_007_199_254_740_991L / (100L * people)) {
      return null;
    }
    return price * people * 100L;
  }

  // 只接受由本次公开核券得到的同店、同一整单报价。不能读本人订单或复用上次的持券实付。
  private static boolean verified(Offer o, String id, long bill) {
    return id.equals(o.shopId())
        && "open".equals(o.admission())
        && "yes".equals(o.applicability())
        && "ordinary".equals(o.kind())
        && "unchecked".equals(o.ownership())
        && o.rulesVersion() != null
        && o.asOf() != null
        && o.payCents() != null
        && o.faceCents() != null
        && o.topUpCents() != null
        && o.spendCents() != null
        && o.topUpCents() == Math.max(0L, bill - o.faceCents())
        && o.spendCents() == o.payCents() + o.topUpCents();
  }

  private String explainOffer(List<Offer> offers, Offer best, boolean incomplete) {
    if (bill() == null) {
      return "请提供同一整单金额。";
    }
    if (incomplete) {
      return "本次核券不完整，暂不估价。";
    }
    if (best != null) {
      return best.spendCents() >= bill()
          ? "新购这张券不比直接付款省钱。"
          : "已核实单券中预计可省" + money(bill() - best.spendCents()) + "。";
    }
    if (offers.isEmpty()) {
      return "未查到在售券。";
    }
    if (offers.stream().allMatch(o -> "no".equals(o.applicability()))) {
      return offers.stream()
          .map(Offer::useReason)
          .filter(Objects::nonNull)
          .distinct()
          .limit(2)
          .collect(Collectors.joining("；"));
    }
    return "购券入口、规则或本次适用性尚未确认，暂不估价。";
  }

  private String summary(List<Item> shops, List<ComparisonRow> rows, Map<String, String> prefs) {
    var points = new java.util.LinkedHashMap<String, String>();
    points.put(
        "distance",
        metric(
            shops,
            i -> i.distance() == null ? null : Math.round(i.distance()),
            "直线距离最近",
            "距离",
            false));
    points.put("score", metric(shops, Item::score, "评分最高", "评分", true));
    points.put("price", metric(shops, Item::avgPrice, "人均最低", "人均", false));
    if (request.discounts()) {
      points.put("discount", discountSummary(rows));
    }
    for (ComparisonRow row : rows) {
      if (row.evidence() == null) {
        continue;
      }
      for (Evidence proof : row.evidence()) {
        points.merge(
            proof.feature(), "第" + row.ordinal() + "家" + verdict(proof) + "。", String::concat);
      }
    }
    String priority = request.priority();
    if (priority == null && request.feature() == null) {
      priority =
          prefs.entrySet().stream()
              .filter(e -> e.getValue().equals("priority"))
              .map(Map.Entry::getKey)
              .sorted()
              .findFirst()
              .orElse(null);
    }
    StringBuilder result = new StringBuilder();
    if (priority != null && points.containsKey(priority)) {
      if ("quiet".equals(priority) || "privateRoom".equals(priority) || "socket".equals(priority)) {
        String topic = priority;
        List<String> supported =
            rows.stream()
                .filter(
                    row ->
                        row.evidence() != null
                            && row.evidence().stream()
                                .anyMatch(
                                    e ->
                                        topic.equals(e.feature())
                                            && e.verdict().equals("supported")
                                            && !e.citations().isEmpty()))
                .map(row -> "第" + row.ordinal() + "家")
                .toList();
        if (supported.size() == 1) {
          result.append("按这项要求，可先看").append(supported.getFirst()).append("。");
        } else if (supported.size() > 1) {
          result.append(String.join("和", supported)).append("均有依据，无法仅凭笔记分出高下。");
        }
      }
      result.append(points.remove(priority));
    }
    points.values().forEach(result::append);
    if (request.people() != null) {
      result.append("按").append(request.people()).append("人和门店人均估算，桌位、包厢需另行确认。");
    }
    return result.toString();
  }

  private static String verdict(Evidence proof) {
    String label =
        switch (proof.feature()) {
          case "quiet" -> proof.period() + "安静";
          case "privateRoom" -> "有包厢";
          default -> "有插座";
        };
    return switch (proof.verdict()) {
      case "supported" -> "有笔记支持“" + label + "”";
      case "contradicted" -> "有与“" + label + "”相反的描述";
      case "conflict" -> "关于“" + label + "”的评价有冲突";
      case "incomplete" -> "的“" + label + "”尚未核验完";
      default -> "缺少能核实“" + label + "”的笔记";
    };
  }

  private <N extends Number & Comparable<N>> String metric(
      List<Item> shops, Function<Item, N> value, String best, String label, boolean higher) {
    List<N> values = shops.stream().map(value).toList();
    var known = values.stream().filter(Objects::nonNull).toList();
    if (known.isEmpty() && label.equals("距离")) {
      return "缺少本轮授权定位或门店坐标，距离未知。";
    }
    if (known.size() < 2) {
      return label + "信息不足，无法比较。";
    }
    N winner =
        known.stream()
            .min(higher ? Comparator.reverseOrder() : Comparator.naturalOrder())
            .orElseThrow();
    List<String> names = new ArrayList<>();
    for (int i = 0; i < values.size(); i++) {
      if (winner.equals(values.get(i))) {
        names.add("第" + request.ordinals().get(i) + "家");
      }
    }
    String scope = known.size() < shops.size() ? "部分门店" + label + "未知，仅看已知项，" : "";
    return scope + String.join("和", names) + (names.size() > 1 ? "并列" : "") + best + "。";
  }

  private String discountSummary(List<ComparisonRow> rows) {
    if (bill() == null) {
      return "请提供相同的整单金额才能估算优惠，人均或人数不能替代账单。";
    }
    String head = "整单" + money(bill()) + "，按有资格新购单张券估算，不叠加，未核实本人资格。";
    var priced =
        rows.stream()
            .filter(r -> r.offer() != null)
            .sorted(Comparator.comparingLong(r -> r.offer().spendCents()))
            .toList();
    if (priced.size() < 2) {
      return head + "可核实的报价不足，无法比较券后支出。";
    }
    var first = priced.getFirst();
    var winners =
        priced.stream()
            .filter(r -> r.offer().spendCents().equals(first.offer().spendCents()))
            .map(r -> "第" + r.ordinal() + "家")
            .toList();
    if (winners.size() > 1) {
      return head + String.join("和", winners) + "的已核实报价并列最低。";
    }
    long delta = priced.get(1).offer().spendCents() - first.offer().spendCents();
    return head
        + "按已核实报价，第"
        + first.ordinal()
        + "家较第"
        + priced.get(1).ordinal()
        + "家少支出"
        + money(delta)
        + "。";
  }

  private static String money(long cents) {
    return BigDecimal.valueOf(cents, 2).stripTrailingZeros().toPlainString() + "元";
  }
}
