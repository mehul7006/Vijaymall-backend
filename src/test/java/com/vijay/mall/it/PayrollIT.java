package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** Staff salary end to end: add a worker, mark absences, read the register, pay salary as an expense, over-pay, cancel. */
@SuppressWarnings({"unchecked", "rawtypes"})
class PayrollIT extends IntegrationTestBase {
  private static final String P = "/api/v1/admin/payroll";
  private static final long SALARY = 3_000_000; // ₹30,000 a month

  /** A month's salary for a number of half days worked, rounded like the server. */
  private static long pay(YearMonth m, long halves) { return (SALARY * halves + m.lengthOfMonth()) / (2L * m.lengthOfMonth()); }

  private static long num(Object o) { return ((Number) o).longValue(); }

  private String bankAccount(String admin) {
    var res = post("/api/v1/admin/money-accounts", admin, Map.of("name", "Salary bank " + UUID.randomUUID().toString().substring(0, 6), "kind", "BANK"));
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
    return res.getBody().get("id").toString();
  }

  private Object salaryHead(String admin) {
    List<Map<String, Object>> heads = getList("/api/v1/admin/expense-heads?activeOnly=true", admin);
    return heads.stream().filter(h -> "Salary".equals(h.get("name"))).findFirst().orElseThrow().get("id");
  }

  @Test
  void salaryLessAbsencesIsOwedAfterTheMonthAndPaymentsCarryForward() {
    String admin = adminToken();
    YearMonth now = YearMonth.now(ZoneId.of("Asia/Kolkata"));
    YearMonth m2 = now.minusMonths(2), m1 = now.minusMonths(1);

    // a worker who joined at the start of the month before last
    var created = post(P + "/staff", admin, Map.of("name", "Ramesh " + UUID.randomUUID().toString().substring(0, 4), "mobile", "9876543210",
        "role", "Helper", "joinedOn", m2.atDay(1).toString(), "monthlySalaryPaise", SALARY));
    assertThat(created.getStatusCode()).as(String.valueOf(created.getBody())).isEqualTo(HttpStatus.CREATED);
    Map staff = (Map) created.getBody().get("staff");
    String id = staff.get("id").toString();
    assertThat(num(staff.get("monthlySalaryPaise"))).isEqualTo(SALARY);

    // month before last: one day absent, two half days (a range); last month: three days absent (a range), then one cleared
    assertThat(post(P + "/staff/" + id + "/absences", admin, Map.of("from", m2.atDay(5).toString(), "kind", "ABSENT")).getStatusCode())
        .isEqualTo(HttpStatus.OK);
    var half = post(P + "/staff/" + id + "/absences", admin, Map.of("from", m2.atDay(6).toString(), "to", m2.atDay(7).toString(), "kind", "HALF_DAY"));
    assertThat(((Map) half.getBody().get("summary"))).containsEntry("absentDays", 1).containsEntry("halfDays", 2);
    post(P + "/staff/" + id + "/absences", admin, Map.of("from", m1.atDay(10).toString(), "to", m1.atDay(12).toString(), "note", "Village"));
    var cleared = post(P + "/staff/" + id + "/present", admin, Map.of("from", m1.atDay(11).toString()));
    Map cal = cleared.getBody();
    assertThat(((Map) cal.get("summary"))).containsEntry("absentDays", 2);
    List<Map> days = (List<Map>) cal.get("days");
    assertThat(days.get(9)).containsEntry("status", "ABSENT").containsEntry("note", "Village");
    assertThat(days.get(10)).containsEntry("status", "PRESENT");

    long earned2 = pay(m2, 2L * m2.lengthOfMonth() - 2 - 2);
    long earned1 = pay(m1, 2L * m1.lengthOfMonth() - 4);
    Map detail = get(P + "/staff/" + id, admin).getBody();
    Map view = (Map) detail.get("staff");
    assertThat(num(view.get("creditedPaise"))).as("the two finished months are owed, this month is not yet").isEqualTo(earned2 + earned1);
    assertThat(num(view.get("payablePaise"))).isEqualTo(earned2 + earned1);
    List<Map> months = (List<Map>) detail.get("months");
    assertThat(months.getFirst()).containsEntry("month", now.toString()).containsEntry("credited", false);
    assertThat(months.getLast()).containsEntry("month", m2.toString()).containsEntry("credited", true);

    // the register shows the marks of last month
    Map register = get(P + "/register?month=" + m1, admin).getBody();
    Map row = ((List<Map>) register.get("rows")).stream().filter(r -> id.equals(r.get("staffId"))).findFirst().orElseThrow();
    List<String> codes = (List<String>) row.get("days");
    assertThat(codes).hasSize(m1.lengthOfMonth());
    assertThat(codes.get(9)).isEqualTo("A");
    assertThat(codes.get(10)).isEqualTo("P");
    assertThat(codes.get(11)).isEqualTo("A");
    assertThat(num(row.get("earnedPaise"))).isEqualTo(earned1);

    // salary is paid on the Expenses page: the salary head needs the worker
    String bank = bankAccount(admin);
    Object head = salaryHead(admin);
    var noStaff = post("/api/v1/admin/expenses", admin, Map.of("headId", head, "amountPaise", 1000, "moneyAccountId", bank));
    assertThat(noStaff.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(String.valueOf(noStaff.getBody())).contains("staffId");

    // paying ₹500 more than owed leaves an advance of ₹500 for next month
    long owed = earned2 + earned1;
    var paid = post("/api/v1/admin/expenses", admin, Map.of("headId", head, "amountPaise", owed + 50_000, "moneyAccountId", bank, "staffId", id));
    assertThat(paid.getStatusCode()).as(String.valueOf(paid.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(paid.getBody()).containsEntry("staffId", id).containsEntry("paidTo", staff.get("name"));
    view = (Map) get(P + "/staff/" + id, admin).getBody().get("staff");
    assertThat(num(view.get("payablePaise"))).isEqualTo(-50_000);
    Map listed = ((List<Map>) get(P + "/staff", admin).getBody().get("staff")).stream().filter(s -> id.equals(s.get("id"))).findFirst().orElseThrow();
    assertThat(num(listed.get("payablePaise"))).isEqualTo(-50_000);

    // cancelling the payment makes the salary owed again
    assertThat(post("/api/v1/admin/expenses/" + paid.getBody().get("id") + "/cancel", admin, Map.of("reason", "wrong amount")).getStatusCode())
        .isEqualTo(HttpStatus.OK);
    view = (Map) get(P + "/staff/" + id, admin).getBody().get("staff");
    assertThat(num(view.get("payablePaise"))).isEqualTo(owed);

    // a raise from the first of this month does not change the finished months
    var raised = post(P + "/staff/" + id + "/salary", admin, Map.of("monthlySalaryPaise", 3_300_000, "effectiveFrom", now.atDay(1).toString()));
    assertThat(raised.getStatusCode()).isEqualTo(HttpStatus.OK);
    view = (Map) raised.getBody().get("staff");
    assertThat(num(view.get("monthlySalaryPaise"))).isEqualTo(3_300_000);
    assertThat(num(view.get("payablePaise"))).isEqualTo(owed);
    assertThat((List<Map>) raised.getBody().get("salaries")).hasSize(2);

    // leaving yesterday (or today when it is the 1st) makes this month's days owed at once and switches the worker off
    LocalDate left = LocalDate.now(ZoneId.of("Asia/Kolkata")).minusDays(1);
    if (left.isBefore(now.atDay(1))) left = now.atDay(1);
    var gone = call(HttpMethod.PUT, P + "/staff/" + id, admin, Map.of("name", staff.get("name"), "mobile", "9876543210", "role", "Helper",
        "joinedOn", m2.atDay(1).toString(), "leftOn", left.toString(), "note", ""), null);
    assertThat(gone.getStatusCode()).as(String.valueOf(gone.getBody())).isEqualTo(HttpStatus.OK);
    view = (Map) gone.getBody().get("staff");
    assertThat(view).containsEntry("active", false);
    assertThat(num(view.get("payablePaise"))).isGreaterThanOrEqualTo(owed);
  }

  @Test
  void badInputIsRefused() {
    String admin = adminToken();
    assertThat(post(P + "/staff", admin, Map.of("name", "", "monthlySalaryPaise", 100)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    var s = post(P + "/staff", admin, Map.of("name", "Suresh", "joinedOn", "2026-06-10", "monthlySalaryPaise", 1_000_000));
    String id = ((Map) s.getBody().get("staff")).get("id").toString();
    // before joining, a backwards range, an unknown kind
    assertThat(post(P + "/staff/" + id + "/absences", admin, Map.of("from", "2026-06-09")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(post(P + "/staff/" + id + "/absences", admin, Map.of("from", "2026-06-20", "to", "2026-06-12")).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(post(P + "/staff/" + id + "/absences", admin, Map.of("from", "2026-06-20", "kind", "LATE")).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(post(P + "/staff/" + id + "/salary", admin, Map.of("monthlySalaryPaise", 5, "effectiveFrom", "2026-06-01")).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get(P + "/register?month=June", admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get(P + "/staff/" + UUID.randomUUID(), admin).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }
}
