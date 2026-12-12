package com.vijay.mall.payroll.app;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.payroll.domain.PayrollCalc;
import com.vijay.mall.payroll.domain.PayrollCalc.Rate;
import com.vijay.mall.payroll.infra.PayrollRepository;
import com.vijay.mall.payroll.infra.PayrollRepository.Absence;
import com.vijay.mall.payroll.infra.PayrollRepository.Payment;
import com.vijay.mall.payroll.infra.PayrollRepository.SalaryRow;
import com.vijay.mall.payroll.infra.PayrollRepository.Staff;
import com.vijay.mall.pos.domain.InvoiceNumbers;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Staff salary and attendance.
 *
 * <p>Each worker has a monthly salary (with its history) and a register of days marked ABSENT or HALF_DAY. A month's salary less
 * its absences is owed once the month is over (or once the worker has left). Salary is paid as an expense under a salary head with
 * the worker picked; what is owed is the owed salary of all months minus every live payment, so paying more than owed leaves a
 * negative balance (an advance) that the next months use up.
 */
@Service
public class PayrollService {
  /** Largest monthly salary accepted (₹1 crore). */
  public static final long MAX_SALARY_PAISE = 1_000_000_000L;
  /** Most days one mark or clear may cover. */
  public static final int MAX_RANGE_DAYS = 366;

  /** Fields of a new worker. */
  @Schema(name = "PayrollStaffInput")
  public record StaffInput(String name, String mobile, String role, LocalDate joinedOn, Long monthlySalaryPaise, String note) {}

  /** A worker's details; the whole set is replaced. {@code leftOn} null = still working; set = last working day (they are switched off). */
  @Schema(name = "PayrollStaffUpdate")
  public record StaffUpdate(String name, String mobile, String role, LocalDate joinedOn, LocalDate leftOn, String note) {}

  /**
   * One month of a worker.
   * @param month yyyy-MM
   * @param credited true when the month's salary is owed (month over, or the worker left); the current month is an estimate
   *                 that counts days not yet marked as present
   * @param paidPaise salary paid in this month (by payment date)
   * @param balancePaise owed after this month: positive = the shop owes the worker, negative = paid in advance
   */
  @Schema(name = "PayrollMonthLine")
  public record MonthLine(String month, int daysInMonth, int employedDays, int presentDays, int absentDays, int halfDays, long earnedPaise,
                          boolean credited, long paidPaise, long balancePaise) {}

  /**
   * A worker with their salary position.
   * @param monthlySalaryPaise the salary in force today (or the first one, before joining)
   * @param creditedPaise salary owed so far (finished months, less absences)
   * @param paidPaise all live salary payments
   * @param payablePaise {@code creditedPaise - paidPaise}: positive = to pay, negative = advance carried forward
   * @param thisMonth the current month so far, or null when they do not work this month
   */
  @Schema(name = "PayrollStaffView")
  public record StaffView(UUID id, String name, String mobile, String role, LocalDate joinedOn, LocalDate leftOn, boolean active, String note,
                          long monthlySalaryPaise, long creditedPaise, long paidPaise, long payablePaise, MonthLine thisMonth) {}

  /** The staff list with totals over the working staff. */
  @Schema(name = "PayrollListing")
  public record Listing(List<StaffView> staff, int activeCount, long totalMonthlyPaise, long totalPayablePaise) {}

  /** A worker with salary history, months newest first and payments newest first. */
  @Schema(name = "PayrollDetail")
  public record Detail(StaffView staff, List<SalaryRow> salaries, List<MonthLine> months, List<Payment> payments) {}

  /** One day of a worker's month: PRESENT, ABSENT, HALF_DAY or NOT_EMPLOYED. */
  @Schema(name = "PayrollDayView")
  public record DayView(LocalDate day, String status, String note) {}

  /** A worker's month day by day. */
  @Schema(name = "PayrollCalendar")
  public record Calendar(UUID staffId, String month, LocalDate today, List<DayView> days, MonthLine summary) {}

  /**
   * One worker's line in the register. {@code days} has one code per day of the month: P present, A absent, H half day, - not
   * employed that day.
   */
  @Schema(name = "PayrollRegisterRow")
  public record RegisterRow(UUID staffId, String name, String role, boolean active, List<String> days, int presentDays, int absentDays,
                            int halfDays, long earnedPaise) {}

  /** Attendance of every worker for one month. */
  @Schema(name = "PayrollRegister")
  public record Register(String month, int daysInMonth, LocalDate today, List<RegisterRow> rows, int presentDays, int absentDays, int halfDays,
                         long earnedPaise) {}

  private final PayrollRepository repo;
  private final AuditService audit;
  private final Clock clock;

  /** Creates the service. */
  public PayrollService(PayrollRepository repo, AuditService audit, Clock clock) {
    this.repo = repo;
    this.audit = audit;
    this.clock = clock;
  }

  private LocalDate today() { return LocalDate.now(clock.withZone(InvoiceNumbers.SHOP_ZONE)); }

  // ---------- reading ----------
  /** Every worker, working ones first, with what each is owed. */
  public Listing list() {
    LocalDate today = today();
    Map<UUID, List<Rate>> rates = repo.allRates();
    Map<UUID, Map<LocalDate, String>> absences = byStaff(repo.absences(null, null, null));
    Map<UUID, List<Payment>> payments = repo.livePayments();
    List<StaffView> out = new ArrayList<>();
    int active = 0;
    long monthly = 0, payable = 0;
    for (Staff s : repo.staff()) {
      StaffView v = view(s, rates.getOrDefault(s.id(), List.of()), absences.getOrDefault(s.id(), Map.of()),
          payments.getOrDefault(s.id(), List.of()), today);
      out.add(v);
      if (s.active()) {
        active++;
        monthly += v.monthlySalaryPaise();
      }
      payable += v.payablePaise();
    }
    return new Listing(out, active, monthly, payable);
  }

  /** One worker with salary history, every month and payments. */
  public Detail detail(UUID id) {
    Staff s = staff(id);
    LocalDate today = today();
    List<SalaryRow> salaries = repo.salaries(id);
    List<Rate> rates = rates(salaries);
    Map<LocalDate, String> absences = kinds(repo.absences(id, null, null));
    List<Payment> all = repo.payments(id);
    List<Payment> live = all.stream().filter(p -> p.voidedAt() == null).toList();
    List<MonthLine> months = new ArrayList<>(ledger(s, rates, absences, live, today));
    StaffView v = view(s, rates, absences, live, today, months);
    java.util.Collections.reverse(months);
    return new Detail(v, salaries, months, all);
  }

  /** A worker's month day by day, with the month's totals; {@code month} null = this month. */
  public Calendar calendar(UUID id, YearMonth month) {
    Staff s = staff(id);
    LocalDate today = today();
    if (month == null) month = YearMonth.from(today);
    List<Rate> rates = rates(repo.salaries(id));
    List<Absence> marks = repo.absences(id, month.atDay(1), month.atEndOfMonth());
    Map<LocalDate, Absence> byDay = new HashMap<>();
    marks.forEach(a -> byDay.put(a.day(), a));
    List<DayView> days = new ArrayList<>();
    for (int d = 1; d <= month.lengthOfMonth(); d++) {
      LocalDate day = month.atDay(d);
      Absence a = byDay.get(day);
      String status = !employed(s, day) ? "NOT_EMPLOYED" : a == null ? "PRESENT" : a.kind();
      days.add(new DayView(day, status, a == null ? "" : a.note()));
    }
    PayrollCalc.Month m = PayrollCalc.month(month, s.joinedOn(), s.leftOn(), rates, kinds(marks));
    MonthLine line = new MonthLine(month.toString(), month.lengthOfMonth(), m.employedDays(), m.presentDays(), m.absentDays(), m.halfDays(),
        m.earnedPaise(), PayrollCalc.credited(month, s.leftOn(), today), 0, 0);
    return new Calendar(id, month.toString(), today, days, line);
  }

  /** Attendance of every worker who worked any day of the month; {@code month} null = this month. */
  public Register register(YearMonth month) {
    LocalDate today = today();
    if (month == null) month = YearMonth.from(today);
    LocalDate first = month.atDay(1), last = month.atEndOfMonth();
    Map<UUID, List<Rate>> rates = repo.allRates();
    Map<UUID, Map<LocalDate, String>> absences = byStaff(repo.absences(null, first, last));
    List<RegisterRow> rows = new ArrayList<>();
    int present = 0, absent = 0, half = 0;
    long earned = 0;
    for (Staff s : repo.staff()) {
      if (s.joinedOn().isAfter(last) || (s.leftOn() != null && s.leftOn().isBefore(first))) continue;
      Map<LocalDate, String> marks = absences.getOrDefault(s.id(), Map.of());
      List<String> codes = new ArrayList<>();
      for (int d = 1; d <= month.lengthOfMonth(); d++) {
        LocalDate day = month.atDay(d);
        String k = marks.get(day);
        codes.add(!employed(s, day) ? "-" : PayrollCalc.ABSENT.equals(k) ? "A" : PayrollCalc.HALF_DAY.equals(k) ? "H" : "P");
      }
      PayrollCalc.Month m = PayrollCalc.month(month, s.joinedOn(), s.leftOn(), rates.getOrDefault(s.id(), List.of()), marks);
      rows.add(new RegisterRow(s.id(), s.name(), s.role(), s.active(), codes, m.presentDays(), m.absentDays(), m.halfDays(), m.earnedPaise()));
      present += m.presentDays();
      absent += m.absentDays();
      half += m.halfDays();
      earned += m.earnedPaise();
    }
    return new Register(month.toString(), month.lengthOfMonth(), today, rows, present, absent, half, earned);
  }

  // ---------- changing ----------
  /**
   * Adds a worker with their monthly salary from the joining day.
   * @throws ApiException 400 with the bad fields
   */
  @Transactional
  public Detail create(UUID actor, StaffInput in) {
    Map<String, String> problems = new LinkedHashMap<>();
    String name = name(in.name(), problems);
    String mobile = mobile(in.mobile(), problems);
    String role = limit(in.role(), "role", 40, problems);
    String note = limit(in.note(), "note", 200, problems);
    if (in.joinedOn() == null) problems.put("joinedOn", "is required");
    salary(in.monthlySalaryPaise(), "monthlySalaryPaise", problems);
    fail(problems);
    UUID id = UUID.randomUUID();
    repo.insert(new Staff(id, name, mobile, role, in.joinedOn(), null, true, note, clock.instant()));
    repo.upsertSalary(id, in.monthlySalaryPaise(), in.joinedOn(), actor, clock.instant());
    audit.log(actor, "CREATE", "payroll_staff", id, name + " monthlyPaise=" + in.monthlySalaryPaise() + " joinedOn=" + in.joinedOn());
    return detail(id);
  }

  /**
   * Changes a worker's details. A leaving day switches them off (salary stops after it); clearing it switches them on again. When the
   * joining day moves earlier than the first salary, that salary starts from the new joining day too.
   */
  @Transactional
  public Detail update(UUID actor, UUID id, StaffUpdate in) {
    Staff old = staff(id);
    Map<String, String> problems = new LinkedHashMap<>();
    String name = name(in.name(), problems);
    String mobile = mobile(in.mobile(), problems);
    String role = limit(in.role(), "role", 40, problems);
    String note = limit(in.note(), "note", 200, problems);
    LocalDate joined = in.joinedOn() == null ? old.joinedOn() : in.joinedOn();
    if (in.leftOn() != null && in.leftOn().isBefore(joined)) problems.put("leftOn", "cannot be before the joining day");
    fail(problems);
    repo.update(new Staff(id, name, mobile, role, joined, in.leftOn(), in.leftOn() == null, note, old.createdAt()));
    List<SalaryRow> salaries = repo.salaries(id);
    if (!salaries.isEmpty() && salaries.get(0).effectiveFrom().isAfter(joined)) {
      repo.upsertSalary(id, salaries.get(0).monthlyPaise(), joined, actor, clock.instant());
    }
    audit.log(actor, "UPDATE", "payroll_staff", id, name + " joinedOn=" + joined + " leftOn=" + in.leftOn());
    return detail(id);
  }

  /** Sets a new monthly salary from a day on; days before it keep the old salary. */
  @Transactional
  public Detail setSalary(UUID actor, UUID id, Long monthlyPaise, LocalDate from) {
    Staff s = staff(id);
    Map<String, String> problems = new LinkedHashMap<>();
    salary(monthlyPaise, "monthlySalaryPaise", problems);
    if (from == null) problems.put("effectiveFrom", "is required");
    else if (from.isBefore(s.joinedOn())) problems.put("effectiveFrom", "cannot be before the joining day " + s.joinedOn());
    fail(problems);
    repo.upsertSalary(id, monthlyPaise, from, actor, clock.instant());
    audit.log(actor, "SALARY", "payroll_staff", id, "monthlyPaise=" + monthlyPaise + " from=" + from);
    return detail(id);
  }

  /**
   * Marks one day or a range (both ends included) ABSENT or HALF_DAY, replacing earlier marks of those days. Future days may be marked
   * (planned leave).
   * @return the calendar of the month of {@code from}
   */
  @Transactional
  public Calendar markAbsent(UUID actor, UUID id, LocalDate from, LocalDate to, String kind, String note) {
    Staff s = staff(id);
    LocalDate end = to == null ? from : to;
    Map<String, String> problems = new LinkedHashMap<>();
    range(s, from, end, problems);
    String k = kind == null ? PayrollCalc.ABSENT : kind.strip().toUpperCase();
    if (!PayrollCalc.ABSENT.equals(k) && !PayrollCalc.HALF_DAY.equals(k)) problems.put("kind", "must be ABSENT or HALF_DAY");
    String n = limit(note, "note", 200, problems);
    fail(problems);
    for (LocalDate d = from; !d.isAfter(end); d = d.plusDays(1)) repo.upsertAbsence(id, d, k, n, actor, clock.instant());
    audit.log(actor, "ABSENCE", "payroll_staff", id, k + " " + from + ".." + end);
    return calendar(id, YearMonth.from(from));
  }

  /**
   * Clears the marks of one day or a range: those days count as present again.
   * @return the calendar of the month of {@code from}
   */
  @Transactional
  public Calendar markPresent(UUID actor, UUID id, LocalDate from, LocalDate to) {
    Staff s = staff(id);
    LocalDate end = to == null ? from : to;
    Map<String, String> problems = new LinkedHashMap<>();
    range(s, from, end, problems);
    fail(problems);
    int n = repo.deleteAbsences(id, from, end);
    if (n > 0) audit.log(actor, "PRESENT", "payroll_staff", id, from + ".." + end + " cleared=" + n);
    return calendar(id, YearMonth.from(from));
  }

  // ---------- arithmetic ----------
  private StaffView view(Staff s, List<Rate> rates, Map<LocalDate, String> absences, List<Payment> live, LocalDate today) {
    return view(s, rates, absences, live, today, ledger(s, rates, absences, live, today));
  }

  private static StaffView view(Staff s, List<Rate> rates, Map<LocalDate, String> absences, List<Payment> live, LocalDate today,
                                List<MonthLine> months) {
    long credited = months.stream().filter(MonthLine::credited).mapToLong(MonthLine::earnedPaise).sum();
    long paid = live.stream().mapToLong(Payment::amountPaise).sum();
    String now = YearMonth.from(today).toString();
    MonthLine thisMonth = months.stream().filter(m -> m.month().equals(now) && m.employedDays() > 0).findFirst().orElse(null);
    long monthly = PayrollCalc.rateOn(rates, today.isBefore(s.joinedOn()) ? s.joinedOn() : today);
    return new StaffView(s.id(), s.name(), s.mobile(), s.role(), s.joinedOn(), s.leftOn(), s.active(), s.note(), Math.max(0, monthly), credited,
        paid, credited - paid, thisMonth);
  }

  /**
   * Every month from joining to now (or to the leaving month), oldest first, with a running balance. Payments dated outside that span
   * count in its first or last month.
   */
  static List<MonthLine> ledger(Staff s, List<Rate> rates, Map<LocalDate, String> absences, List<Payment> live, LocalDate today) {
    YearMonth first = YearMonth.from(s.joinedOn());
    YearMonth last = YearMonth.from(today);
    if (s.leftOn() != null && YearMonth.from(s.leftOn()).isBefore(last)) last = YearMonth.from(s.leftOn());
    if (last.isBefore(first)) last = first;
    Map<YearMonth, Long> paidIn = new HashMap<>();
    for (Payment p : live) {
      YearMonth m = YearMonth.from(p.paidAt().atZone(InvoiceNumbers.SHOP_ZONE));
      if (m.isBefore(first)) m = first;
      if (m.isAfter(last)) m = last;
      paidIn.merge(m, p.amountPaise(), Long::sum);
    }
    List<MonthLine> out = new ArrayList<>();
    long balance = 0;
    for (YearMonth m = first; !m.isAfter(last); m = m.plusMonths(1)) {
      PayrollCalc.Month c = PayrollCalc.month(m, s.joinedOn(), s.leftOn(), rates, absences);
      boolean credited = PayrollCalc.credited(m, s.leftOn(), today);
      long paid = paidIn.getOrDefault(m, 0L);
      balance += (credited ? c.earnedPaise() : 0) - paid;
      out.add(new MonthLine(m.toString(), m.lengthOfMonth(), c.employedDays(), c.presentDays(), c.absentDays(), c.halfDays(), c.earnedPaise(),
          credited, paid, balance));
    }
    return out;
  }

  // ---------- helpers ----------
  private Staff staff(UUID id) { return repo.find(id).orElseThrow(() -> ApiException.notFound("Staff member")); }

  private static boolean employed(Staff s, LocalDate day) {
    return !day.isBefore(s.joinedOn()) && (s.leftOn() == null || !day.isAfter(s.leftOn()));
  }

  private static List<Rate> rates(List<SalaryRow> rows) {
    return rows.stream().map(r -> new Rate(r.effectiveFrom(), r.monthlyPaise())).toList();
  }

  private static Map<LocalDate, String> kinds(List<Absence> marks) {
    Map<LocalDate, String> out = new HashMap<>();
    marks.forEach(a -> out.put(a.day(), a.kind()));
    return out;
  }

  private static Map<UUID, Map<LocalDate, String>> byStaff(List<Absence> marks) {
    Map<UUID, Map<LocalDate, String>> out = new HashMap<>();
    marks.forEach(a -> out.computeIfAbsent(a.staffId(), k -> new HashMap<>()).put(a.day(), a.kind()));
    return out;
  }

  private static void range(Staff s, LocalDate from, LocalDate to, Map<String, String> problems) {
    if (from == null) {
      problems.put("from", "is required");
      return;
    }
    if (to.isBefore(from)) problems.put("to", "cannot be before the first day");
    else if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_RANGE_DAYS) problems.put("to", "at most " + MAX_RANGE_DAYS + " days at a time");
    else if (from.isBefore(s.joinedOn())) problems.put("from", "cannot be before the joining day " + s.joinedOn());
    else if (s.leftOn() != null && to.isAfter(s.leftOn())) problems.put("to", "cannot be after the leaving day " + s.leftOn());
  }

  private static String name(String v, Map<String, String> problems) {
    String n = v == null ? "" : v.strip();
    if (n.isEmpty() || n.length() > 80) problems.put("name", "1 to 80 characters");
    return n;
  }

  private static String mobile(String v, Map<String, String> problems) {
    String m = v == null ? "" : v.replaceAll("[\\s-]", "");
    if (!m.isEmpty() && !m.matches("\\d{10}")) problems.put("mobile", "must be 10 digits");
    return m;
  }

  private static String limit(String v, String field, int max, Map<String, String> problems) {
    String s = v == null ? "" : v.strip();
    if (s.length() > max) problems.put(field, "at most " + max + " characters");
    return s;
  }

  private static void salary(Long paise, String field, Map<String, String> problems) {
    if (paise == null) problems.put(field, "is required");
    else if (paise < 0 || paise > MAX_SALARY_PAISE) problems.put(field, "must be between 0 and " + MAX_SALARY_PAISE);
  }

  private static void fail(Map<String, String> problems) {
    if (problems.isEmpty()) return;
    if (problems.size() == 1) {
      var only = problems.entrySet().iterator().next();
      throw ApiException.validation(only.getKey(), only.getValue());
    }
    throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Please check the highlighted fields", Map.of("fields", problems));
  }
}
