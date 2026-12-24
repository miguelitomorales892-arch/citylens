package com.citylens.agent.tools;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.regex.Pattern;

/** 只按门店登记的每日时段推算，不推断节假日安排、临时营业或是否仍接单。 */
public final class BusinessHours {
  public enum State {
    OPEN,
    CLOSED,
    UNKNOWN
  }

  private static final String CLOCK = "((?:[01][0-9]|2[0-3]):[0-5][0-9])";
  private static final Pattern SHIFT = Pattern.compile(CLOCK + "\\h*[-–—]\\h*" + CLOCK);
  private static final Pattern BREAK = Pattern.compile("[,，;；、]|(?<=[0-9])\\h+(?=[0-9])");

  private BusinessHours() {}

  /** visit 已转换为门店当地时间。任意一段无法核实，整条登记按未知处理。 */
  public static State evaluate(String hours, LocalDateTime visit, boolean specialDay) {
    if (specialDay || visit == null || hours == null || hours.length() > 64) {
      return State.UNKNOWN;
    }
    LocalTime at = visit.toLocalTime();
    boolean open = false;
    for (String segment : BREAK.split(hours, -1)) {
      var match = SHIFT.matcher(segment.strip());
      if (!match.matches()) {
        return State.UNKNOWN;
      }
      LocalTime start = LocalTime.parse(match.group(1));
      LocalTime end = LocalTime.parse(match.group(2));
      if (start.equals(end)) {
        return State.UNKNOWN;
      }
      // 跨午夜的每日班次包含今日开门后的时段，以及昨日开门延续到今日打烊前的时段。
      open |=
          start.isBefore(end)
              ? !at.isBefore(start) && at.isBefore(end)
              : !at.isBefore(start) || at.isBefore(end);
    }
    return open ? State.OPEN : State.CLOSED;
  }
}
