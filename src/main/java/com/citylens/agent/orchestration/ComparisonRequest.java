package com.citylens.agent.orchestration;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 仅解析本页序号和公开条件。序号从 1 开始，是否仍指向本人看到的门店由会话层核实。 */
record ComparisonRequest(
    List<Integer> ordinals,
    Integer people,
    Long billCents,
    String priority,
    String feature,
    String period,
    boolean discounts,
    String issue) {
  private static final String ANY = "不限时段";
  private static final Pattern SPLIT_NUMBER =
      Pattern.compile("[0-9.一二两三四五六七八九十][\\s\\p{Z}]+[0-9.一二两三四五六七八九十]");
  private static final String SELECT = "请用当前页的不同序号选择两到三家店，例如“对比第1家和第3家”。";
  private static final String TERMS = "请说明要比较的项目，例如距离、人均或晚餐安静程度。比较用券支出请给出同一整单金额。";
  private static final Pattern PREFIX =
      Pattern.compile("^(?:请问?|麻烦)?(?:帮我|给我)?(?:对比|比较|比一比|比比)(?:一下|下|看看)?");
  private static final Pattern SHOP = Pattern.compile("第([0-9零〇一二两三四五六七八九十百]+)家(?:店铺?)?");
  private static final Pattern JOIN = Pattern.compile("和|与|及|跟|还有|以及|还是|对比|比较|比|[、,，]");
  private static final Pattern OTHER =
      Pattern.compile("订单|下单|支付|付款|抢券|秒杀|退款|回执|交易|领券|帮我买|购买|核销|进度|第[^家，,]{1,4}张券");
  private static final Pattern OWNED = Pattern.compile("我(?:有|已领)?的(?:优惠)?券|已买|已有|已购|持有|持券|手里|本人");
  private static final Pattern PEOPLE =
      Pattern.compile("(?:哪(?:一)?家(?:更)?适合|适合|我们)?([0-9一二两三四五六七八九十]+)个?人(?:一起)?(?:聚餐|吃饭|用餐)?");
  private static final Pattern BILL =
      Pattern.compile(
          "(?:同一)?(?:整单|账单|整桌)(?:金额|消费|合计)?(?:为|是)?((?:[1-9][0-9]{0,5}|0)(?:\\.[0-9]{1,2})?)元?");
  private static final Pattern PARTS = Pattern.compile("[,，、;；和与]|(?<=元)(?=哪)|(?<=人)(?=整单|账单|哪)");
  private static final Pattern PERIOD = Pattern.compile("(?:工作日|周末)?(?:晚餐|晚上|午餐|下午)|工作日|周末");
  private static final Set<String> FEATURES = Set.of("quiet", "privateRoom", "socket");

  static ComparisonRequest clarify(String prompt) {
    return new ComparisonRequest(List.of(), null, null, null, null, ANY, false, prompt);
  }

  static ComparisonRequest parse(String raw) {
    if (raw == null) {
      return null;
    }
    String text = raw.replaceAll("[\\s\\p{Z}]+", "").replaceFirst("[？?。！!]+$", "");
    if (OTHER.matcher(text).find()) {
      return null;
    }
    var prefix = PREFIX.matcher(text);
    boolean explicit = prefix.find();
    if (explicit) {
      text = text.substring(prefix.end());
    }
    var shops = SHOP.matcher(text);
    if (!shops.find()) {
      // “比较安静的咖啡店”中的“比较”只是程度副词。
      return explicit && text.matches(".*(?:[和与跟]|哪家|[两三23]家|第.*家).*") ? clarify(SELECT) : null;
    }
    if (!explicit && !shops.find()) {
      return null;
    }
    if (SPLIT_NUMBER.matcher(raw).find()) {
      return clarify("数字中间有空格，请确认门店序号、人数和整单金额。");
    }
    shops.reset();
    var ordinals = new ArrayList<Integer>(3);
    int end = 0;
    while (shops.find()) {
      String separator = text.substring(end, shops.start());
      boolean valid =
          end == 0 ? separator.matches("(?:(?:当前页|这页|本页)的?)?") : JOIN.matcher(separator).matches();
      int ordinal = number(shops.group(1));
      if (!valid
          || ordinal < 1
          || ordinal > 20
          || ordinals.contains(ordinal)
          || ordinals.size() == 3
          || shops.group(1).contains("两")) {
        return clarify(SELECT);
      }
      ordinals.add(ordinal);
      end = shops.end();
    }
    if (ordinals.size() < 2) {
      return clarify(SELECT);
    }
    String tail = text.substring(end).replaceFirst("^[，,、]?(?:的|比一比|比比|对比一下|比较一下)?[，,、]?", "");
    if (OWNED.matcher(tail).find()) {
      return clarify("对比仅按新购单券估算。已有券请先选一家店，另做本人单店核验。");
    }
    return details(List.copyOf(ordinals), tail);
  }

  private static ComparisonRequest details(List<Integer> ordinals, String tail) {
    Integer people = null;
    Long bill = null;
    String feature = null;
    String period = ANY;
    String priority = null;
    var topics = new HashSet<String>();
    boolean explicitBill = BILL.matcher(tail).find();
    for (String part : PARTS.split(tail)) {
      if (part.isEmpty() || part.matches("哪家(?:更好|更合适|更推荐)|各有什么优缺点")) {
        continue;
      }
      var group = PEOPLE.matcher(part);
      if (group.matches()) {
        if (people != null || number(group.group(1)) == 0) {
          return clarify("请给出一个共同的用餐人数，范围是 1 到 99 人。");
        }
        people = number(group.group(1));
        continue;
      }
      var amount = BILL.matcher(part);
      if (amount.matches()) {
        if (bill != null) {
          return clarify("请给出一个共同的整单金额。");
        }
        bill = new BigDecimal(amount.group(1)).movePointRight(2).longValueExact();
        if (bill == 0) {
          return clarify("整单金额需要大于零。");
        }
        continue;
      }
      var when = PERIOD.matcher(part);
      boolean timed = when.find();
      if (timed) {
        String requested = when.group().replace("晚上", "晚餐");
        if (!period.equals(ANY) && !period.equals(requested)) {
          return clarify("请指定一个共同的安静时段。");
        }
        period = requested;
        part = when.replaceFirst("");
      }
      boolean prefer = part.contains("优先") || part.contains("最重要") || part.startsWith("更看重");
      String topic = topic(part, explicitBill);
      if (topic == null || timed && !topic.equals("quiet")) {
        return clarify(TERMS);
      }
      if (FEATURES.contains(topic)) {
        if (feature != null && !topic.equals(feature)) {
          return clarify("一次请选一项环境条件，例如安静、包厢或插座。");
        }
        feature = topic;
      }
      if (prefer) {
        if (priority != null && !topic.equals(priority)) {
          return clarify("请指定一项最看重的条件，也可以直接比较各项差异。");
        }
        priority = topic;
      }
      topics.add(topic);
    }
    if (priority == null && topics.size() == 1) {
      priority = topics.iterator().next();
    }
    return new ComparisonRequest(
        ordinals,
        people,
        bill,
        priority,
        feature,
        period,
        bill != null || topics.contains("discount"),
        null);
  }

  private static String topic(String part, boolean explicitBill) {
    String key =
        part.replaceFirst("^(?:哪一?家(?:店)?的?|谁家|谁|优先看?|更看重)", "")
            .replaceFirst("(?:优先|最重要|呢|吗)$", "")
            .replaceFirst("^更", "");
    return switch (key) {
      case "近", "最近", "距离", "距离更近", "离我近", "离我更近" -> "distance";
      case "评分", "评分高", "评分更高", "评分最高", "分数更高" -> "score";
      case "人均", "人均价", "人均低", "人均更低", "人均便宜", "人均更便宜", "价格" -> "price";
      case "便宜" -> explicitBill ? "discount" : "price";
      case "优惠",
              "优惠券",
              "有券",
              "有优惠券",
              "券",
              "用券",
              "划算",
              "省",
              "省钱",
              "用券更省",
              "用券更省钱",
              "用券更划算",
              "用券更便宜",
              "券后更便宜",
              "券后更省",
              "券后价" ->
          "discount";
      case "安静", "安静程度", "清静", "最安静" -> "quiet";
      case "有包厢", "有包间", "包间", "包厢" -> "privateRoom";
      case "插座", "有插座" -> "socket";
      default -> null;
    };
  }

  /** 只接受一至九十九的规范数字，不把店号、金额或不完整的数字当作人数。 */
  private static int number(String text) {
    if (text.matches("[1-9][0-9]?")) {
      return Integer.parseInt(text);
    }
    String digits = "零一二三四五六七八九";
    if (text.equals("两")) {
      return 2;
    }
    if (text.length() == 1 && digits.contains(text)) {
      return digits.indexOf(text);
    }
    if (!text.matches("[二三四五六七八九]?十[一二三四五六七八九]?")) {
      return 0;
    }
    int tens = text.startsWith("十") ? 1 : digits.indexOf(text.charAt(0));
    return tens * 10 + (text.endsWith("十") ? 0 : digits.indexOf(text.charAt(text.length() - 1)));
  }
}
