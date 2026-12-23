package com.citylens.agent.notes;

import com.citylens.agent.dto.ShopPlan;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 选店与原文复查只解释站内短语，不接收客户端传入的笔记编号、内容、版本或地址。 */
public record NoteQuestion(String ordinal, String name, String feature, String period) {
  static final String ANY = "不限时段";
  private static final String WHEN = "(?:工作日|周末)?(?:午餐|下午|晚餐|晚上)|工作日|周末";
  private static final Pattern PERIOD = Pattern.compile(WHEN);
  private static final Pattern INSPECT =
      Pattern.compile(
          "(?:请问|看看|查查)?(?:第([1-9]|1[0-9]|20|[一二三四五六七八九十]|十[一二三四五六七八九]|二十)家(?:店铺|店)?"
              + "|([\\p{IsHan}]{2,24})?这家(?:店铺|店)?)?[，,]?"
              + "(?:("
              + WHEN
              + ")?(?:也|是否|是不是)?(?:有|有没有)?(安静|清静|包厢|包间|驻唱|插座)(?:吗|呢|么)"
              + "|有依据吗|有什么依据|有笔记吗|有证据吗|再看看原文|查看原文|原文是什么|刚才那篇笔记呢|这篇笔记提供了什么依据|恢复刚才那条评价"
              + "|适合看书[，,]是不是有插座)");
  private static final Pattern TIMED_PREFERENCE =
      Pattern.compile("(最好|希望|优先|必须|要求|一定要)?(" + WHEN + ")(安静|清静)(最重要|优先|必须)?");

  private static String clean(String raw) {
    return raw.strip().replaceFirst("[？?。！!]$", "");
  }

  public static NoteQuestion parse(String raw) {
    String text = clean(raw);
    var match = INSPECT.matcher(text);
    if (!match.matches()) {
      return null;
    }
    String term = match.group(4);
    String feature =
        switch (term) {
          case null -> text.endsWith("插座") ? "socket" : null;
          case "包厢", "包间" -> "privateRoom";
          case "驻唱" -> "music";
          case "插座" -> "socket";
          default -> "quiet";
        };
    return new NoteQuestion(match.group(1), match.group(2), feature, match.group(3));
  }

  public static ShopPlan timedPreference(String raw) {
    var match = TIMED_PREFERENCE.matcher(clean(raw));
    if (!match.matches() || (match.group(1) != null && match.group(4) != null)) {
      return null;
    }
    String term = match.group(1) != null ? match.group(1) : match.group(4);
    String strength =
        switch (term) {
          case null -> "prefer";
          case "必须", "要求", "一定要" -> "required";
          case "最重要", "优先" -> "priority";
          default -> "prefer";
        };
    return new ShopPlan("discover", Map.of("preferences.quiet", strength), Set.of(), null);
  }

  public static String time(String text) {
    var matcher = PERIOD.matcher(text);
    return matcher.find() ? matcher.group().replace("晚上", "晚餐") : ANY;
  }

  public NoteQuestion resolve(NoteQuestion last, Map<String, String> preferences, String saved) {
    if (feature == null && last != null) {
      return last;
    }
    String which = feature == null ? (preferences.isEmpty() ? "quiet" : null) : feature;
    String fallback = feature == null ? saved : ANY;
    return new NoteQuestion(null, null, which, period == null ? fallback : time(period));
  }
}
