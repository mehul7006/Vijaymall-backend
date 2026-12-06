package com.vijay.mall.payroll.domain;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;

/**
 * Salary arithmetic, free of the database so it can be tested on its own.
 *
 * <p>A day's salary is the monthly salary in force that day divided by the number of days in that month. An ABSENT day earns
 * nothing, a HALF_DAY half; days before joining or after leaving earn nothing, as do days before the first salary was set.
 * Amounts are counted in half days per salary rate and rounded once per month and rate (to the nearest paisa), so a full month
 * at one salary always earns exactly that salary.
 */
public final class PayrollCalc {
  /** Absence kind: no salary for the day. */
  public static final String ABSENT = "ABSENT";
  /** Absence kind: half the day's salary. */
  public static final String HALF_DAY = "HALF_DAY";

  /** A monthly salary from a day on. */
  public record Rate(LocalDate from, long monthlyPaise) {}

  /**
   * What one month adds up to for one worker.
   * @param employedDays days of the month between joining and leaving (both included)
   * @param presentDays employed days not marked absent or half day
   * @param absentDays days marked ABSENT
   * @param halfDays days marked HALF_DAY
   * @param earnedPaise the month's salary after absences
   */
  public record Month(YearMonth month, int employedDays, int presentDays, int absentDays, int halfDays, long earnedPaise) {}

  private PayrollCalc() {}

  /**
   * One month of one worker.
   * @param rates salaries, oldest first
   * @param absences kind per day (only the days in this month are read)
   * @param leftOn last working day, or null while still working
   */
  public static Month month(YearMonth month, LocalDate joinedOn, LocalDate leftOn, List<Rate> rates, Map<LocalDate, String> absences) {
    int days = month.lengthOfMonth();
    LocalDate first = month.atDay(1).isBefore(joinedOn) ? joinedOn : month.atDay(1);
    LocalDate last = leftOn != null && leftOn.isBefore(month.atEndOfMonth()) ? leftOn : month.atEndOfMonth();
    int employed = 0, present = 0, absent = 0, half = 0;
    long earned = 0;
    // half days worked at the current rate; flushed (rounded) whenever the rate changes and at the end
    long rate = -1, halves = 0;
    for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
      employed++;
      String kind = absences.get(d);
      int worked = 2;
      if (ABSENT.equals(kind)) { absent++; worked = 0; }
      else if (HALF_DAY.equals(kind)) { half++; worked = 1; }
      else present++;
      long r = rateOn(rates, d);
      if (r != rate) {
        earned += pay(rate, halves, days);
        rate = r;
        halves = 0;
      }
      halves += worked;
    }
    earned += pay(rate, halves, days);
    return new Month(month, employed, present, absent, half, earned);
  }

  /** The monthly salary on a day, or -1 when none was set yet. */
  public static long rateOn(List<Rate> rates, LocalDate day) {
    long r = -1;
    for (Rate x : rates) {
      if (x.from().isAfter(day)) break;
      r = x.monthlyPaise();
    }
    return r;
  }

  /** {@code halves} half days at {@code monthly} in a month of {@code days} days, rounded to the nearest paisa. */
  private static long pay(long monthly, long halves, int days) {
    if (monthly <= 0 || halves == 0) return 0;
    long denominator = 2L * days;
    return (monthly * halves + denominator / 2) / denominator;
  }

  /**
   * True when a month's salary is owed: the month is over (it ended before {@code today}'s month started), or the worker left
   * before today and the month is not after the month they left in.
   */
  public static boolean credited(YearMonth month, LocalDate leftOn, LocalDate today) {
    if (month.isBefore(YearMonth.from(today))) return true;
    return leftOn != null && leftOn.isBefore(today) && !month.isAfter(YearMonth.from(leftOn));
  }
}
