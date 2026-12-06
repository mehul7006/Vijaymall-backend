package com.vijay.mall.payroll.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.payroll.domain.PayrollCalc.Rate;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PayrollCalcTest {
  private static final YearMonth NOV = YearMonth.of(2026, 11); // 30 days
  private static final YearMonth DEC = YearMonth.of(2026, 12); // 31 days
  private static final List<Rate> TEN_K = List.of(new Rate(LocalDate.of(2026, 1, 1), 1_000_000)); // ₹10,000 a month

  @Test
  void fullMonthEarnsExactlyTheSalary() {
    var m = PayrollCalc.month(DEC, LocalDate.of(2026, 1, 1), null, TEN_K, Map.of());
    assertThat(m.earnedPaise()).isEqualTo(1_000_000);
    assertThat(m.employedDays()).isEqualTo(31);
    assertThat(m.presentDays()).isEqualTo(31);
  }

  @Test
  void absentDayCostsOneDayOfThatMonthAndHalfDayHalf() {
    // November has 30 days: a day is 10,000 / 30 = ₹333.33
    var m = PayrollCalc.month(NOV, LocalDate.of(2026, 1, 1), null, TEN_K,
        Map.of(LocalDate.of(2026, 11, 3), PayrollCalc.ABSENT, LocalDate.of(2026, 11, 4), PayrollCalc.HALF_DAY));
    assertThat(m.absentDays()).isEqualTo(1);
    assertThat(m.halfDays()).isEqualTo(1);
    assertThat(m.presentDays()).isEqualTo(28);
    // 28.5 days of 30: 1,000,000 * 57 / 60 = 950,000
    assertThat(m.earnedPaise()).isEqualTo(950_000);

    // December has 31 days: 2 absent days leave 29/31 of the salary, rounded to the paisa
    var d = PayrollCalc.month(DEC, LocalDate.of(2026, 1, 1), null, TEN_K,
        Map.of(LocalDate.of(2026, 12, 1), PayrollCalc.ABSENT, LocalDate.of(2026, 12, 2), PayrollCalc.ABSENT));
    assertThat(d.earnedPaise()).isEqualTo(Math.round(1_000_000 * 29 / 31.0));
  }

  @Test
  void joiningMidMonthCountsOnlyFromTheJoiningDay() {
    var m = PayrollCalc.month(NOV, LocalDate.of(2026, 11, 16), null, TEN_K, Map.of());
    assertThat(m.employedDays()).isEqualTo(15);
    assertThat(m.earnedPaise()).isEqualTo(500_000);
    // a month before joining earns nothing
    assertThat(PayrollCalc.month(YearMonth.of(2026, 10), LocalDate.of(2026, 11, 16), null, TEN_K, Map.of()).earnedPaise()).isZero();
  }

  @Test
  void leavingStopsTheSalaryAfterTheLastDay() {
    var m = PayrollCalc.month(NOV, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 11, 10), TEN_K, Map.of());
    assertThat(m.employedDays()).isEqualTo(10);
    assertThat(m.earnedPaise()).isEqualTo(Math.round(1_000_000 * 10 / 30.0));
  }

  @Test
  void raiseMidMonthAppliesFromItsDayOn() {
    List<Rate> rates = List.of(new Rate(LocalDate.of(2026, 1, 1), 1_000_000), new Rate(LocalDate.of(2026, 11, 16), 1_200_000));
    var m = PayrollCalc.month(NOV, LocalDate.of(2026, 1, 1), null, rates, Map.of());
    // 15 days at 10,000/30 and 15 days at 12,000/30
    assertThat(m.earnedPaise()).isEqualTo(500_000 + 600_000);
    assertThat(PayrollCalc.rateOn(rates, LocalDate.of(2026, 11, 15))).isEqualTo(1_000_000);
    assertThat(PayrollCalc.rateOn(rates, LocalDate.of(2026, 11, 16))).isEqualTo(1_200_000);
    assertThat(PayrollCalc.rateOn(rates, LocalDate.of(2025, 12, 31))).isEqualTo(-1);
  }

  @Test
  void monthIsOwedOnceOverOrOnceTheWorkerLeft() {
    LocalDate today = LocalDate.of(2026, 12, 6);
    assertThat(PayrollCalc.credited(NOV, null, today)).isTrue();
    assertThat(PayrollCalc.credited(DEC, null, today)).isFalse();
    // left on 3 December: December's few days are owed straight away
    assertThat(PayrollCalc.credited(DEC, LocalDate.of(2026, 12, 3), today)).isTrue();
    // leaving later this month: not yet
    assertThat(PayrollCalc.credited(DEC, LocalDate.of(2026, 12, 20), today)).isFalse();
  }
}
