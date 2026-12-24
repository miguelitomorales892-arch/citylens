package com.citylens.agent.tools;

import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Objects;

/** 只解释一次批查的证据。活动准入与用券规则是两件事。 */
public final class VoucherRules {
  private VoucherRules() {}

  record Admission(String state, String reason) {}

  record Usage(String state, String reason, String version, Long topUp, Long spend, Long saving) {
    private Usage(String state, String reason, String version) {
      this(state, reason, version, null, null, null);
    }
  }

  private static final Admission UNKNOWN = new Admission("unknown", "暂时无法核实入口状态");
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter OPENING =
      DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");

  /** 原服务在批量读取中用 LocalDateTime.now() 检查闭区间。用请求前后时刻包住它。 */
  static Admission admission(Voucher v, Instant start, Instant finish, ZoneId zone) {
    if (v.getOrderable() == null) {
      return UNKNOWN;
    }
    if (v.getType() == 0) {
      return v.getOrderable() ? new Admission("open", "普通券在售，个人资格以原页面为准") : UNKNOWN;
    }
    // 本组合部署的 JDBC 和数据库会话使用 UTC。不能把其他本地时间当成 UTC 比较。
    if (!zone.normalized().equals(ZoneOffset.UTC)
        || finish.isBefore(start)
        || v.getBeginTime() == null
        || v.getEndTime() == null
        || v.getBeginTime().isAfter(v.getEndTime())
        || v.getStock() == null
        || v.getStock() < 0) {
      return UNKNOWN;
    }
    LocalDateTime before = LocalDateTime.ofInstant(start, zone);
    LocalDateTime after = LocalDateTime.ofInstant(finish, zone);
    if (v.getOrderable()) {
      return v.getStock() > 0
              && !before.isBefore(v.getBeginTime())
              && !after.isAfter(v.getEndTime())
          ? new Admission("open", "核验时限时入口开放，不保证能抢到")
          : UNKNOWN;
    }
    if (after.isBefore(v.getBeginTime())) {
      Instant opening = v.getBeginTime().toInstant(ZoneOffset.UTC);
      String time = OPENING.format(opening.atZone(BUSINESS_ZONE));
      return new Admission("closed", "活动尚未开始，预计北京时间 " + time + " 开抢");
    }
    if (before.isAfter(v.getEndTime())) {
      return new Admission("closed", "活动已结束");
    }
    if (v.getStock() == 0) {
      return new Admission("closed", "核验时库存为零，已售罄");
    }
    return UNKNOWN;
  }

  // 仅隔离样本中的整单券经人工核对。它们适用于全部商品、所有时段和用餐方式，
  // 只能使用一张，抵扣不超过面额或账单，可补差，没有额外费用。原文变化即失效。
  private static final String TEXT = "V1：全时段全单抵扣，单张使用，不叠加，可补差，无附加费";
  private static final String VERSION = "1";
  private static final Map<String, Rule> RULES =
      Map.of(
          "841001", new Rule(840001, "A券", 8900, 10000, 0, null, TEXT),
          "841002", new Rule(840001, "B券", 16900, 20000, 0, null, TEXT),
          "831101", new Rule(830101, "B券", 16900, 20000, 0, null, TEXT),
          "841003", new Rule(840002, "免费券", 0, 1000, 0, null, TEXT),
          "841004", new Rule(840002, "门槛券", 5900, 10000, 30000, null, TEXT + "，满300元可用"),
          "841005",
              new Rule(
                  840002,
                  "过期券",
                  4900,
                  10000,
                  0,
                  LocalDate.of(2020, 1, 1),
                  TEXT + "，有效期至2020-01-01"));

  private record Rule(
      long shop, String title, long pay, long face, long minimum, LocalDate until, String text) {
    boolean matches(long shopId, String name, Long price, Long value, String original) {
      return shop == shopId
          && title.equals(name)
          && Objects.equals(pay, price)
          && Objects.equals(face, value)
          && text.equals(original);
    }

    boolean expired(Instant asOf) {
      return until != null && asOf.atZone(BUSINESS_ZONE).toLocalDate().isAfter(until);
    }

    boolean matchesHeld(VoucherOrder order) {
      return order != null
          && Objects.equals(order.getShopIdSnapshot(), shop)
          && Objects.equals(order.getVoucherTypeSnapshot(), 0)
          && title.equals(order.getTitleSnapshot())
          && text.equals(order.getRulesSnapshot());
    }
  }

  static boolean applicable(VoucherTools.Offer offer, long shop, long bill) {
    Rule rule = RULES.get(offer.id());
    return rule != null
        && "open".equals(offer.admission())
        && "ordinary".equals(offer.kind())
        && Long.toString(shop).equals(offer.shopId())
        && rule.matches(shop, offer.title(), offer.payCents(), offer.faceCents(), offer.rules())
        && !rule.expired(offer.asOf())
        && bill >= rule.minimum();
  }

  /** 只允许准确命中已核对的普通券，购买不代表满足某笔消费的使用门槛。 */
  public static String checkoutVersion(Voucher voucher, Instant now) {
    if (voucher == null
        || voucher.getId() == null
        || voucher.getShopId() == null
        || !Integer.valueOf(0).equals(voucher.getType())
        || !Integer.valueOf(1).equals(voucher.getStatus())) {
      return null;
    }
    Rule rule = RULES.get(voucher.getId().toString());
    return rule != null
            && !rule.expired(now)
            && rule.matches(
                voucher.getShopId(),
                voucher.getTitle(),
                voucher.getPayValue(),
                voucher.getActualValue(),
                voucher.getRules())
        ? VERSION
        : null;
  }

  static Usage usage(
      Voucher v, Admission gate, String ownership, VoucherOrder held, Long bill, Instant asOf) {
    Rule rule = RULES.get(v.getId().toString());
    if (rule == null
        || v.getType() != 0
        || !rule.matches(
            v.getShopId(), v.getTitle(), v.getPayValue(), v.getActualValue(), v.getRules())) {
      return new Usage("unknown", "没有一致的结构化规则，请向商家确认使用限制", null);
    }
    boolean inWallet = ownership.equals("held");
    if (inWallet && !rule.matchesHeld(held)) {
      return new Usage("unknown", "持有券的规则快照不完整或已变化，请核对券包", null);
    }
    return quote(rule, gate, ownership, bill, asOf);
  }

  /** 对比仅复用本轮公开批次。同一张券按新账单重算，不携带历史买入价或本人持券状态。 */
  static Usage publicQuote(VoucherTools.Offer offer, long shop, long bill) {
    Rule rule = RULES.get(offer.id());
    if (rule == null
        || !"ordinary".equals(offer.kind())
        || !"unchecked".equals(offer.ownership())
        || !Long.toString(shop).equals(offer.shopId())
        || offer.asOf() == null
        || !VERSION.equals(offer.rulesVersion())
        || !rule.matches(shop, offer.title(), offer.payCents(), offer.faceCents(), offer.rules())) {
      return new Usage("unknown", "没有一致的结构化规则", null);
    }
    return quote(
        rule,
        new Admission(offer.admission(), offer.admissionReason()),
        "unchecked",
        bill,
        offer.asOf());
  }

  private static Usage quote(Rule rule, Admission gate, String ownership, Long bill, Instant asOf) {
    boolean inWallet = ownership.equals("held");
    if (rule.expired(asOf)) {
      return new Usage("no", "已过使用期限", VERSION);
    }
    if (bill == null) {
      return new Usage("unknown", "请提供本次整单金额，按单张券计算", VERSION);
    }
    if (bill < rule.minimum()) {
      return new Usage("no", "整单金额未达到使用门槛", VERSION);
    }
    if (ownership.equals("unknown")) {
      return new Usage("unknown", "暂时无法核实本人持券情况", VERSION);
    }
    if (!inWallet) {
      if (!ownership.equals("unchecked")
          && !ownership.equals("unconfirmed")
          && !ownership.equals("cancelled")) {
        return new Usage("unknown", "请先核对已有订单，暂不按重新购买计算", VERSION);
      }
      if (!gate.state().equals("open")) {
        return new Usage("unknown", "未确认可购，暂不估算", VERSION);
      }
    }
    long topUp = bill - Math.min(rule.face(), bill);
    long spend = Math.addExact(topUp, inWallet ? 0 : rule.pay());
    String reason = inWallet ? "使用已持有的单张券，历史成本单列" : "仅按新购单张券估算，以原页面资格为准";
    return new Usage("yes", reason, VERSION, topUp, spend, bill - spend);
  }
}
