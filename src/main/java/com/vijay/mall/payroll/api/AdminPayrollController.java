package com.vijay.mall.payroll.api;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.payroll.app.PayrollService;
import com.vijay.mall.payroll.app.PayrollService.Calendar;
import com.vijay.mall.payroll.app.PayrollService.Detail;
import com.vijay.mall.payroll.app.PayrollService.Listing;
import com.vijay.mall.payroll.app.PayrollService.Register;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin only (everything under /admin): staff salary and attendance. Salary is paid on the Expenses page under a salary head with the
 * worker picked; this controller shows what each worker is owed.
 */
@RestController
@RequestMapping("/api/v1/admin/payroll")
public class AdminPayrollController {
  /** Request body of a new worker; the salary counts from {@code joinedOn}. */
  @Schema(name = "PayrollStaffBody")
  public record StaffBody(String name, String mobile, String role, LocalDate joinedOn, Long monthlySalaryPaise, String note) {}

  /** Request body of a change to a worker (every field replaced). {@code leftOn} set = left on that day; null = still working. */
  @Schema(name = "PayrollStaffUpdateBody")
  public record StaffUpdateBody(String name, String mobile, String role, LocalDate joinedOn, LocalDate leftOn, String note) {}

  /** Request body of a new monthly salary from a day on. */
  @Schema(name = "PayrollSalaryBody")
  public record SalaryBody(Long monthlySalaryPaise, LocalDate effectiveFrom) {}

  /** Request body to mark days: {@code to} left out = one day; {@code kind} ABSENT (default) or HALF_DAY. */
  @Schema(name = "PayrollAbsenceBody")
  public record AbsenceBody(LocalDate from, LocalDate to, String kind, String note) {}

  /** Request body to clear marks (the days count as present again): {@code to} left out = one day. */
  @Schema(name = "PayrollPresentBody")
  public record PresentBody(LocalDate from, LocalDate to) {}

  private final PayrollService payroll;

  /** Creates the controller. */
  public AdminPayrollController(PayrollService payroll) { this.payroll = payroll; }

  /** Every worker with their salary and what they are owed (negative = paid in advance). */
  @GetMapping("/staff")
  public Listing list() { return payroll.list(); }

  /** Adds a worker. */
  @PostMapping("/staff")
  @ResponseStatus(HttpStatus.CREATED)
  public Detail create(@RequestBody StaffBody b) {
    return payroll.create(CurrentUser.id(), new PayrollService.StaffInput(b.name(), b.mobile(), b.role(), b.joinedOn(), b.monthlySalaryPaise(), b.note()));
  }

  /** One worker: salary history, month by month salary and payments. */
  @GetMapping("/staff/{id}")
  public Detail get(@PathVariable UUID id) { return payroll.detail(id); }

  /** Changes a worker's details, or records the day they left. */
  @PutMapping("/staff/{id}")
  public Detail update(@PathVariable UUID id, @RequestBody StaffUpdateBody b) {
    return payroll.update(CurrentUser.id(), id, new PayrollService.StaffUpdate(b.name(), b.mobile(), b.role(), b.joinedOn(), b.leftOn(), b.note()));
  }

  /** Sets a new monthly salary from a day on. */
  @PostMapping("/staff/{id}/salary")
  public Detail salary(@PathVariable UUID id, @RequestBody SalaryBody b) {
    return payroll.setSalary(CurrentUser.id(), id, b.monthlySalaryPaise(), b.effectiveFrom());
  }

  /** A worker's month day by day ({@code month} is yyyy-MM, default this month). */
  @GetMapping("/staff/{id}/attendance")
  public Calendar attendance(@PathVariable UUID id, @RequestParam(required = false) String month) { return payroll.calendar(id, month(month)); }

  /** Marks one day or a range absent or half day. */
  @PostMapping("/staff/{id}/absences")
  public Calendar absent(@PathVariable UUID id, @RequestBody AbsenceBody b) {
    return payroll.markAbsent(CurrentUser.id(), id, b.from(), b.to(), b.kind(), b.note());
  }

  /** Clears the marks of one day or a range: present again. */
  @PostMapping("/staff/{id}/present")
  public Calendar present(@PathVariable UUID id, @RequestBody PresentBody b) {
    return payroll.markPresent(CurrentUser.id(), id, b.from(), b.to());
  }

  /** Present and absent register of every worker for a month ({@code month} is yyyy-MM, default this month). */
  @GetMapping("/register")
  public Register register(@RequestParam(required = false) String month) { return payroll.register(month(month)); }

  private YearMonth month(String m) {
    if (m == null || m.isBlank()) return null; // the service's this month
    try {
      return YearMonth.parse(m.strip());
    } catch (DateTimeParseException e) {
      throw ApiException.validation("month", "must look like 2026-12");
    }
  }
}
