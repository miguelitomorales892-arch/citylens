package com.citylens.agent.tools;

import static com.citylens.agent.tools.BusinessHours.State.CLOSED;
import static com.citylens.agent.tools.BusinessHours.State.OPEN;
import static com.citylens.agent.tools.BusinessHours.State.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class BusinessHoursTest {
  private static final LocalDate DAY = LocalDate.of(2026, 12, 31);
  private static final LocalDateTime NOON = DAY.atTime(12, 0);

  @Test
  void includesOpeningButExcludesClosingForBothRegisteredFormats() {
    assertEquals(CLOSED, BusinessHours.evaluate("10:00-22:00", DAY.atTime(9, 59, 59), false));
    assertEquals(OPEN, BusinessHours.evaluate("10:00-22:00", DAY.atTime(10, 0), false));
    assertEquals(OPEN, BusinessHours.evaluate("11:00–23:00", DAY.atTime(22, 59, 59), false));
    assertEquals(CLOSED, BusinessHours.evaluate("11:00–23:00", DAY.atTime(23, 0), false));
  }

  @Test
  void checksYesterdayShiftAfterMidnightEvenAcrossYearBoundary() {
    String overnight = "20:00-02:00";
    LocalDateTime midnight = DAY.plusDays(1).atStartOfDay();
    assertEquals(CLOSED, BusinessHours.evaluate(overnight, DAY.atTime(19, 59), false));
    assertEquals(OPEN, BusinessHours.evaluate(overnight, DAY.atTime(20, 0), false));
    assertEquals(OPEN, BusinessHours.evaluate(overnight, midnight, false));
    assertEquals(OPEN, BusinessHours.evaluate(overnight, midnight.plusMinutes(119), false));
    assertEquals(CLOSED, BusinessHours.evaluate(overnight, midnight.plusHours(2), false));
    assertEquals(CLOSED, BusinessHours.evaluate("20:00-00:00", midnight, false));
  }

  @ParameterizedTest
  @ValueSource(strings = {"11:00-14:00,17:30-22:00", "11:00 – 14:00； 17:30–22:00"})
  void respectsTheBreakBetweenShifts(String hours) {
    assertEquals(OPEN, BusinessHours.evaluate(hours, NOON, false));
    assertEquals(CLOSED, BusinessHours.evaluate(hours, DAY.atTime(14, 0), false));
    assertEquals(OPEN, BusinessHours.evaluate(hours, DAY.atTime(17, 30), false));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        " ",
        "00:00-00:00",
        "10:00-10:00",
        "9:00-21:00",
        "09:60-22:00",
        "10:00-24:00",
        "11:00-23:00,",
        "11:00-23:00;25:00-26:00",
        "11:00-23:00;13:00-13:00",
        "10:00-22:00（节假日另定）",
        "周末 10:00-22:00"
      })
  void rejectsIncompleteOrAmbiguousSchedulesEvenIfFirstShiftMatches(String hours) {
    assertEquals(UNKNOWN, BusinessHours.evaluate(hours, NOON, false));
  }

  @Test
  void refusesToInferSpecialDayHoursOrMissingVisit() {
    assertEquals(UNKNOWN, BusinessHours.evaluate("10:00-22:00", NOON, true));
    assertEquals(UNKNOWN, BusinessHours.evaluate("20:00-02:00", DAY.atStartOfDay(), true));
    assertEquals(UNKNOWN, BusinessHours.evaluate("10:00-22:00", null, false));
    assertEquals(UNKNOWN, BusinessHours.evaluate("11:00-23:00".repeat(1000), NOON, false));
  }
}
