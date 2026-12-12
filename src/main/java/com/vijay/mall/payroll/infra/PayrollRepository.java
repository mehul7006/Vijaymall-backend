package com.vijay.mall.payroll.infra;

import com.vijay.mall.payroll.domain.PayrollCalc.Rate;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Stores staff, their salaries and absences ({@code payroll_staff}, {@code payroll_salary}, {@code payroll_absence}), and reads the
 * salary expenses paid to them ({@code expense.staff_id}).
 */
@Repository
public class PayrollRepository {
  /** One worker. {@code leftOn} is null while they still work here. */
  @Schema(name = "PayrollStaff")
  public record Staff(UUID id, String name, String mobile, String role, LocalDate joinedOn, LocalDate leftOn, boolean active, String note,
                      Instant createdAt) {}

  /** One salary row: the monthly salary from {@code effectiveFrom} on. */
  @Schema(name = "PayrollSalaryRow")
  public record SalaryRow(UUID id, long monthlyPaise, LocalDate effectiveFrom, Instant createdAt) {}

  /** One marked day. */
  @Schema(name = "PayrollAbsence")
  public record Absence(UUID staffId, LocalDate day, String kind, String note) {}

  /** One salary payment (a salary expense of the worker); {@code voidedAt} is set when it was cancelled. */
  @Schema(name = "PayrollPayment")
  public record Payment(UUID expenseId, Instant paidAt, long amountPaise, String accountName, String accountKind, String reference, String note,
                        Instant voidedAt) {}

  private final JdbcClient jdbc;

  PayrollRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  private static Instant instant(ResultSet rs, String c) throws SQLException {
    Timestamp t = rs.getTimestamp(c);
    return t == null ? null : t.toInstant();
  }

  private static LocalDate date(ResultSet rs, String c) throws SQLException {
    Date d = rs.getDate(c);
    return d == null ? null : d.toLocalDate();
  }

  private static Date sqlDate(LocalDate d) { return d == null ? null : Date.valueOf(d); }

  private static Timestamp ts(Instant i) { return i == null ? null : Timestamp.from(i); }

  private static Staff staffRow(ResultSet rs, int i) throws SQLException {
    return new Staff(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("mobile"), rs.getString("role"), date(rs, "joined_on"),
        date(rs, "left_on"), rs.getBoolean("active"), rs.getString("note"), instant(rs, "created_at"));
  }

  // ---------- staff ----------
  /** Every worker: working ones first, then A to Z. */
  public List<Staff> staff() {
    return jdbc.sql("select * from payroll_staff order by active desc, lower(name), id").query(PayrollRepository::staffRow).list();
  }

  /** One worker. */
  public Optional<Staff> find(UUID id) {
    return jdbc.sql("select * from payroll_staff where id = :id").param("id", id).query(PayrollRepository::staffRow).optional();
  }

  /** True when at least one worker is switched on (a salary expense must then say whom it pays). */
  public boolean anyActive() {
    return jdbc.sql("select exists(select 1 from payroll_staff where active)").query(Boolean.class).single();
  }

  /** Adds a worker. */
  public void insert(Staff s) {
    jdbc.sql("insert into payroll_staff (id, name, mobile, role, joined_on, left_on, active, note, created_at) "
        + "values (:id, :name, :mobile, :role, :joined, :left, :active, :note, :now)").param("id", s.id()).param("name", s.name())
        .param("mobile", s.mobile()).param("role", s.role()).param("joined", sqlDate(s.joinedOn())).param("left", sqlDate(s.leftOn()))
        .param("active", s.active()).param("note", s.note()).param("now", ts(s.createdAt())).update();
  }

  /** Overwrites a worker's details. */
  public void update(Staff s) {
    jdbc.sql("update payroll_staff set name = :name, mobile = :mobile, role = :role, joined_on = :joined, left_on = :left, active = :active, "
        + "note = :note where id = :id").param("id", s.id()).param("name", s.name()).param("mobile", s.mobile()).param("role", s.role())
        .param("joined", sqlDate(s.joinedOn())).param("left", sqlDate(s.leftOn())).param("active", s.active()).param("note", s.note()).update();
  }

  // ---------- salary ----------
  /** A worker's salary rows, oldest first. */
  public List<SalaryRow> salaries(UUID staffId) {
    return jdbc.sql("select id, monthly_paise, effective_from, created_at from payroll_salary where staff_id = :s order by effective_from")
        .param("s", staffId).query((rs, i) -> new SalaryRow(rs.getObject("id", UUID.class), rs.getLong("monthly_paise"), date(rs, "effective_from"),
            instant(rs, "created_at"))).list();
  }

  /** Salary rates of every worker, oldest first per worker. */
  public Map<UUID, List<Rate>> allRates() {
    Map<UUID, List<Rate>> out = new HashMap<>();
    jdbc.sql("select staff_id, monthly_paise, effective_from from payroll_salary order by staff_id, effective_from").query(rs -> {
      out.computeIfAbsent(rs.getObject("staff_id", UUID.class), k -> new ArrayList<>())
          .add(new Rate(date(rs, "effective_from"), rs.getLong("monthly_paise")));
    });
    return out;
  }

  /** Sets the monthly salary from a day on (replacing a salary already set for that same day). */
  public void upsertSalary(UUID staffId, long monthlyPaise, LocalDate from, UUID actor, Instant now) {
    jdbc.sql("insert into payroll_salary (id, staff_id, monthly_paise, effective_from, created_by, created_at) values (:id, :s, :m, :f, :by, :now) "
        + "on conflict (staff_id, effective_from) do update set monthly_paise = excluded.monthly_paise, created_by = excluded.created_by, "
        + "created_at = excluded.created_at").param("id", UUID.randomUUID()).param("s", staffId).param("m", monthlyPaise)
        .param("f", sqlDate(from)).param("by", actor).param("now", ts(now)).update();
  }

  /** Removes salary rows dated before a day (used when the joining day moves later). */
  public void deleteSalariesBefore(UUID staffId, LocalDate day) {
    jdbc.sql("delete from payroll_salary where staff_id = :s and effective_from < :d").param("s", staffId).param("d", sqlDate(day)).update();
  }

  // ---------- absences ----------
  /** Marked days of one worker (or of everyone when {@code staffId} is null) from {@code from} to {@code to}, both included. */
  public List<Absence> absences(UUID staffId, LocalDate from, LocalDate to) {
    return jdbc.sql("select staff_id, day, kind, note from payroll_absence where (cast(:s as uuid) is null or staff_id = :s) "
        + "and (cast(:f as date) is null or day >= :f) and (cast(:t as date) is null or day <= :t) order by day")
        .param("s", staffId).param("f", sqlDate(from)).param("t", sqlDate(to))
        .query((rs, i) -> new Absence(rs.getObject("staff_id", UUID.class), date(rs, "day"), rs.getString("kind"), rs.getString("note"))).list();
  }

  /** Marks one day absent or half day (replacing an earlier mark of that day). */
  public void upsertAbsence(UUID staffId, LocalDate day, String kind, String note, UUID actor, Instant now) {
    jdbc.sql("insert into payroll_absence (staff_id, day, kind, note, created_by, created_at) values (:s, :d, :k, :n, :by, :now) "
        + "on conflict (staff_id, day) do update set kind = excluded.kind, note = excluded.note, created_by = excluded.created_by, "
        + "created_at = excluded.created_at").param("s", staffId).param("d", sqlDate(day)).param("k", kind).param("n", note)
        .param("by", actor).param("now", ts(now)).update();
  }

  /** Clears the marks of a worker from {@code from} to {@code to} (both included): those days count as present again. */
  public int deleteAbsences(UUID staffId, LocalDate from, LocalDate to) {
    return jdbc.sql("delete from payroll_absence where staff_id = :s and day >= :f and day <= :t").param("s", staffId)
        .param("f", sqlDate(from)).param("t", sqlDate(to)).update();
  }

  // ---------- payments ----------
  /** Salary payments of a worker, newest first, cancelled ones included. */
  public List<Payment> payments(UUID staffId) {
    return jdbc.sql("select e.id, e.paid_at, e.amount_paise, a.name account_name, a.kind account_kind, e.reference, e.note, e.voided_at "
        + "from expense e join money_account a on a.id = e.money_account_id where e.staff_id = :s order by e.paid_at desc, e.id")
        .param("s", staffId).query((rs, i) -> new Payment(rs.getObject("id", UUID.class), instant(rs, "paid_at"), rs.getLong("amount_paise"),
            rs.getString("account_name"), rs.getString("account_kind"), rs.getString("reference"), rs.getString("note"), instant(rs, "voided_at")))
        .list();
  }

  /** Live (not cancelled) salary payments of every worker: paid time and amount per worker, oldest first. */
  public Map<UUID, List<Payment>> livePayments() {
    Map<UUID, List<Payment>> out = new HashMap<>();
    jdbc.sql("select staff_id, id, paid_at, amount_paise from expense where staff_id is not null and voided_at is null order by paid_at")
        .query(rs -> {
          out.computeIfAbsent(rs.getObject("staff_id", UUID.class), k -> new ArrayList<>())
              .add(new Payment(rs.getObject("id", UUID.class), instant(rs, "paid_at"), rs.getLong("amount_paise"), "", "", "", "", null));
        });
    return out;
  }
}
