package com.vijay.mall.expense.infra;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.persistence.BoundedCount;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Stores expense heads and expenses ({@code expense_head}, {@code expense}). */
@Repository
public class ExpenseRepository {
  /** One kind of expense the admin can pick. */
  public record Head(UUID id, String name, boolean active) {}

  /**
   * One expense with its head and account names. {@code voidedAt} is set once it was cancelled. {@code staffId} and {@code staffName}
   * are set on a salary paid to a worker.
   */
  public record Expense(UUID id, UUID headId, String headName, long amountPaise, UUID moneyAccountId, String accountName, String accountKind,
                        Instant paidAt, String paidTo, String reference, String note, UUID createdBy, Instant createdAt, Instant voidedAt,
                        String voidReason, UUID staffId, String staffName) {
    /** An expense not paid to a worker. */
    public Expense(UUID id, UUID headId, String headName, long amountPaise, UUID moneyAccountId, String accountName, String accountKind,
                   Instant paidAt, String paidTo, String reference, String note, UUID createdBy, Instant createdAt, Instant voidedAt,
                   String voidReason) {
      this(id, headId, headName, amountPaise, moneyAccountId, accountName, accountKind, paidAt, paidTo, reference, note, createdBy, createdAt,
          voidedAt, voidReason, null, null);
    }
  }

  /**
   * List filter; every part optional. {@code from} is included, {@code to} is not. {@code hideStaffPay} leaves out salaries (see
   * {@link #STAFF_PAY_WORDS}) and anything paid to a worker, also from the totals.
   */
  public record Filter(UUID headId, UUID accountId, Instant from, Instant to, boolean includeVoided, boolean hideStaffPay) {
    /** A filter that shows staff pay. */
    public Filter(UUID headId, UUID accountId, Instant from, Instant to, boolean includeVoided) {
      this(headId, accountId, from, to, includeVoided, false);
    }
  }

  /** A head with one of these words in its name (any case) is staff pay; a regular expression for both Java and PostgreSQL. */
  public static final String STAFF_PAY_WORDS = "salary|salaries|wage|payroll|પગાર";

  /** What one head cost in a range. */
  public record HeadTotal(UUID headId, String headName, long totalPaise, long count) {}

  private static final String SELECT = "select e.id, e.head_id, h.name head_name, e.amount_paise, e.money_account_id, a.name account_name, a.kind account_kind, "
      + "e.paid_at, e.paid_to, e.reference, e.note, e.created_by, e.created_at, e.voided_at, e.void_reason, e.staff_id, s.name staff_name "
      + "from expense e join expense_head h on h.id = e.head_id join money_account a on a.id = e.money_account_id "
      + "left join payroll_staff s on s.id = e.staff_id ";
  private static final String RANGE = "(cast(:a as uuid) is null or e.money_account_id = :a) and (cast(:f as timestamptz) is null or e.paid_at >= :f) "
      + "and (cast(:t as timestamptz) is null or e.paid_at < :t) "
      + "and (not :s or (e.staff_id is null and not exists (select 1 from expense_head sh where sh.id = e.head_id and sh.name ~* '" + STAFF_PAY_WORDS + "')))";
  private static final String WHERE = "where (cast(:h as uuid) is null or e.head_id = :h) and " + RANGE + " and (:v or e.voided_at is null) ";

  private final JdbcClient jdbc;

  ExpenseRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  private static Instant instant(ResultSet rs, String c) throws SQLException {
    Timestamp t = rs.getTimestamp(c);
    return t == null ? null : t.toInstant();
  }

  private static Timestamp ts(Instant i) { return i == null ? null : Timestamp.from(i); }

  private Expense row(ResultSet rs, int i) throws SQLException {
    return new Expense(rs.getObject("id", UUID.class), rs.getObject("head_id", UUID.class), rs.getString("head_name"), rs.getLong("amount_paise"),
        rs.getObject("money_account_id", UUID.class), rs.getString("account_name"), rs.getString("account_kind"), instant(rs, "paid_at"),
        rs.getString("paid_to"), rs.getString("reference"), rs.getString("note"), rs.getObject("created_by", UUID.class), instant(rs, "created_at"),
        instant(rs, "voided_at"), rs.getString("void_reason"), rs.getObject("staff_id", UUID.class), rs.getString("staff_name"));
  }

  private static Head head(ResultSet rs, int i) throws SQLException {
    return new Head(rs.getObject("id", UUID.class), rs.getString("name"), rs.getBoolean("active"));
  }

  /** All heads, A to Z; {@code activeOnly} leaves out switched-off ones. */
  public List<Head> heads(boolean activeOnly) {
    return jdbc.sql("select id, name, active from expense_head where (not :a or active) order by lower(name), id").param("a", activeOnly)
        .query(ExpenseRepository::head).list();
  }

  /** One head. */
  public Optional<Head> head(UUID id) {
    return jdbc.sql("select id, name, active from expense_head where id = :id").param("id", id).query(ExpenseRepository::head).optional();
  }

  /** True when another head already has this name (ignoring case). */
  public boolean headNameTaken(String name, UUID exceptId) {
    return jdbc.sql("select exists(select 1 from expense_head where lower(name) = lower(:n) and (cast(:x as uuid) is null or id <> :x))")
        .param("n", name).param("x", exceptId).query(Boolean.class).single();
  }

  /** Adds an active head. */
  public void insertHead(UUID id, String name, Instant now) {
    jdbc.sql("insert into expense_head (id, name, active, created_at) values (:id, :n, true, :now)").param("id", id).param("n", name)
        .param("now", ts(now)).update();
  }

  /** Renames a head and switches it on or off. */
  public void updateHead(UUID id, String name, boolean active) {
    jdbc.sql("update expense_head set name = :n, active = :a where id = :id").param("id", id).param("n", name).param("a", active).update();
  }

  /** Adds an expense. */
  public void insert(UUID id, UUID headId, long amountPaise, UUID accountId, Instant paidAt, String paidTo, String reference, String note, UUID actor,
                     Instant now) {
    insert(id, headId, amountPaise, accountId, paidAt, paidTo, reference, note, actor, now, null);
  }

  /** Adds an expense, paid to a worker when {@code staffId} is set (a salary). */
  public void insert(UUID id, UUID headId, long amountPaise, UUID accountId, Instant paidAt, String paidTo, String reference, String note, UUID actor,
                     Instant now, UUID staffId) {
    jdbc.sql("insert into expense (id, head_id, amount_paise, money_account_id, paid_at, paid_to, reference, note, created_by, created_at, staff_id) "
        + "values (:id, :h, :amt, :acc, :at, :to, :ref, :note, :by, :now, :staff)").param("id", id).param("h", headId).param("amt", amountPaise)
        .param("acc", accountId).param("at", ts(paidAt)).param("to", paidTo).param("ref", reference).param("note", note).param("by", actor)
        .param("now", ts(now)).param("staff", staffId).update();
  }

  /** One expense. */
  public Optional<Expense> find(UUID id) {
    return jdbc.sql(SELECT + "where e.id = :id").param("id", id).query(this::row).optional();
  }

  /** Marks an expense cancelled; false when it was already cancelled. */
  public boolean markVoided(UUID id, Instant now, String reason) {
    return jdbc.sql("update expense set voided_at = :now, void_reason = :r where id = :id and voided_at is null").param("id", id)
        .param("now", ts(now)).param("r", reason).update() == 1;
  }

  /** Expenses, newest first. */
  public Page<Expense> page(Filter f, int page, int size) {
    List<Expense> rows = jdbc.sql(SELECT + WHERE + "order by e.paid_at desc, e.id limit :n offset :o").param("h", f.headId()).param("a", f.accountId())
        .param("f", ts(f.from())).param("t", ts(f.to())).param("v", f.includeVoided()).param("s", f.hideStaffPay()).param("n", size + 1).param("o", (long) page * size)
        .query(this::row).list();
    return BoundedCount.assemble(rows, page, size, () -> jdbc.sql("select count(*) from (select 1 from expense e " + WHERE + " limit "
        + (BoundedCount.CAP + 1) + ") c").param("h", f.headId()).param("a", f.accountId()).param("f", ts(f.from())).param("t", ts(f.to()))
        .param("v", f.includeVoided()).param("s", f.hideStaffPay()).query(Long.class).single());
  }

  /** Total of the live (not cancelled) expenses that match the filter. */
  public long total(Filter f) {
    return jdbc.sql("select coalesce(sum(e.amount_paise), 0) from expense e where e.voided_at is null and (cast(:h as uuid) is null or e.head_id = :h) and "
        + RANGE).param("h", f.headId()).param("a", f.accountId()).param("f", ts(f.from())).param("t", ts(f.to())).param("s", f.hideStaffPay()).query(Long.class).single();
  }

  /** Total of live expenses per head for the filter (its head is ignored), biggest first. */
  public List<HeadTotal> totalsByHead(Filter f) {
    return jdbc.sql("select h.id, h.name, coalesce(sum(e.amount_paise), 0) total, count(*) n from expense e join expense_head h on h.id = e.head_id "
        + "where e.voided_at is null and " + RANGE + " group by h.id, h.name order by total desc, h.name")
        .param("a", f.accountId()).param("f", ts(f.from())).param("t", ts(f.to())).param("s", f.hideStaffPay())
        .query((rs, i) -> new HeadTotal(rs.getObject("id", UUID.class), rs.getString("name"), rs.getLong("total"), rs.getLong("n"))).list();
  }
}
