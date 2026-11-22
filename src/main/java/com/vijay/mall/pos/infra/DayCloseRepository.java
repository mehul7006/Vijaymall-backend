package com.vijay.mall.pos.infra;

import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reads for the shift opening choice and the end-of-day report: the last closing, how each shift was opened, every money-in and money-out
 * entry of a day, and the cash that left the drawer.
 */
@Repository
public class DayCloseRepository {
  /** The last closed shift of the shop: the cash its cashier counted. */
  public record LastClosing(UUID shiftId, UUID cashierId, String cashierName, Instant closedAt, long countedCashPaise) {}

  /** How a shift was opened. */
  public record Opening(String mode, Long basePaise, long adjustmentPaise, Long previousClosingPaise, String note) {}

  /** One shift as the day report shows it. */
  public record ShiftRow(UUID id, UUID cashierId, String cashierName, Instant openedAt, long openingFloatPaise, String openingMode, long openingAdjustmentPaise,
                         Long previousClosingPaise, String openingNote, Instant closedAt, Long expectedCashPaise, Long countedCashPaise, Long variancePaise,
                         String closeNote) {}

  /**
   * One line of the day report. {@code direction} IN or OUT; {@code category} SALE, CREDIT_REPAYMENT, ONLINE_ORDER, OTHER_IN, REFUND, EXPENSE,
   * SUPPLIER_PAYMENT or OTHER_OUT; {@code mode} CASH, UPI, CARD, BANK... when known; {@code accountKind} of the money account (CASH, BANK...) when known.
   */
  @Schema(name = "DayCloseEntry")
  public record Entry(Instant at, String direction, String category, String description, String reference, String mode, long amountPaise, String accountName,
                      String accountKind, String by) {}

  private final JdbcClient jdbc;

  DayCloseRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  private static Timestamp ts(Instant i) { return Timestamp.from(i); }

  private static Instant instant(java.sql.ResultSet rs, String c) throws java.sql.SQLException {
    Timestamp t = rs.getTimestamp(c);
    return t == null ? null : t.toInstant();
  }

  /** The most recently closed shift of anyone, or empty when none was ever closed. */
  public Optional<LastClosing> lastClosing() {
    return jdbc.sql("select h.id, h.cashier_id, coalesce(u.name, u.mobile, '') cashier_name, h.closed_at, h.counted_cash_paise from pos_shift h "
        + "left join users u on u.id = h.cashier_id where h.closed_at is not null and h.counted_cash_paise is not null order by h.closed_at desc, h.id limit 1")
        .query((rs, i) -> new LastClosing(rs.getObject("id", UUID.class), rs.getObject("cashier_id", UUID.class), rs.getString("cashier_name"),
            instant(rs, "closed_at"), rs.getLong("counted_cash_paise"))).optional();
  }

  /** Stores how a shift was opened. */
  public void saveOpening(UUID shiftId, String mode, long base, long adjustment, Long previousClosing, String note) {
    jdbc.sql("update pos_shift set opening_mode = :m, opening_base_paise = :b, opening_adjustment_paise = :a, previous_closing_paise = :p, opening_note = :n "
        + "where id = :id").param("id", shiftId).param("m", mode).param("b", base).param("a", adjustment).param("p", previousClosing).param("n", note).update();
  }

  /** How a shift was opened. */
  public Optional<Opening> opening(UUID shiftId) {
    return jdbc.sql("select opening_mode, opening_base_paise, opening_adjustment_paise, previous_closing_paise, opening_note from pos_shift where id = :id")
        .param("id", shiftId).query((rs, i) -> new Opening(rs.getString("opening_mode"), (Long) rs.getObject("opening_base_paise"),
            rs.getLong("opening_adjustment_paise"), (Long) rs.getObject("previous_closing_paise"), rs.getString("opening_note"))).optional();
  }

  /**
   * Cash that left the drawer in {@code [from, to)} other than refunds: expenses and supplier payments paid from a CASH money account, and hand-entered
   * OUT movements on one. A cancelled expense counts for nothing.
   */
  public long drawerCashOut(Instant from, Instant to) {
    return jdbc.sql("select (select coalesce(sum(e.amount_paise), 0) from expense e join money_account a on a.id = e.money_account_id "
        + "where a.kind = 'CASH' and e.voided_at is null and e.paid_at >= :f and e.paid_at < :t) "
        + "+ (select coalesce(sum(p.amount_paise), 0) from purchase_payment p join money_account a on a.id = p.money_account_id "
        + "where a.kind = 'CASH' and p.reference <> 'LEGACY' and p.paid_at >= :f and p.paid_at < :t) "
        + "+ (select coalesce(sum(m.amount_paise), 0) from money_account_entry m join money_account a on a.id = m.money_account_id "
        + "where a.kind = 'CASH' and m.direction = 'OUT' and m.source_type is null and m.at >= :f and m.at < :t)")
        .param("f", ts(from)).param("t", ts(to)).query(Long.class).single();
  }

  /** Cash that came into the drawer in {@code [from, to)} other than bills and repayments: hand-entered IN movements on a CASH account. */
  public long drawerOtherCashIn(Instant from, Instant to) {
    return jdbc.sql("select coalesce(sum(m.amount_paise), 0) from money_account_entry m join money_account a on a.id = m.money_account_id "
        + "where a.kind = 'CASH' and m.direction = 'IN' and m.source_type is null and m.at >= :f and m.at < :t").param("f", ts(from)).param("t", ts(to))
        .query(Long.class).single();
  }

  /** The shifts opened in {@code [from, to)}, oldest first. */
  public List<ShiftRow> shifts(Instant from, Instant to) {
    return jdbc.sql("select h.id, h.cashier_id, coalesce(u.name, u.mobile, '') cashier_name, h.opened_at, h.opening_float_paise, h.opening_mode, "
        + "h.opening_adjustment_paise, h.previous_closing_paise, h.opening_note, h.closed_at, h.expected_cash_paise, h.counted_cash_paise, h.variance_paise, h.note "
        + "from pos_shift h left join users u on u.id = h.cashier_id where h.opened_at >= :f and h.opened_at < :t order by h.opened_at, h.id")
        .param("f", ts(from)).param("t", ts(to)).query((rs, i) -> new ShiftRow(rs.getObject("id", UUID.class), rs.getObject("cashier_id", UUID.class),
            rs.getString("cashier_name"), instant(rs, "opened_at"), rs.getLong("opening_float_paise"), rs.getString("opening_mode"),
            rs.getLong("opening_adjustment_paise"), (Long) rs.getObject("previous_closing_paise"), rs.getString("opening_note"), instant(rs, "closed_at"),
            (Long) rs.getObject("expected_cash_paise"), (Long) rs.getObject("counted_cash_paise"), (Long) rs.getObject("variance_paise"), rs.getString("note")))
        .list();
  }

  /**
   * Every money-in and money-out entry in {@code [from, to)}, oldest first. Credit given on a bill is not money in, so only the paid lines of a bill
   * appear. A cancelled expense and the entries expenses post to money accounts are left out (the expense itself is the entry).
   */
  public List<Entry> entries(Instant from, Instant to) {
    String sql = "select * from ("
        + "select s.created_at at, 'IN' dir, 'SALE' cat, 'Bill ' || s.invoice_no descr, coalesce(p.reference, '') ref, p.mode mode, p.amount_paise amt, "
        + "a.name acc, a.kind acck, coalesce(u.name, u.mobile, '') by_name from pos_payment p join pos_sale s on s.id = p.sale_id "
        + "left join money_account a on a.id = p.money_account_id left join users u on u.id = s.cashier_id "
        + "where p.mode <> 'CREDIT' and s.created_at >= :f and s.created_at < :t "
        + "union all select c.created_at, 'IN', 'CREDIT_REPAYMENT', 'Credit repayment ' || c.receipt_no, coalesce(l.reference, ''), l.mode, l.amount_paise, "
        + "a.name, a.kind, coalesce(u.name, u.mobile, '') from credit_payment_line l join credit_payment c on c.id = l.payment_id "
        + "left join money_account a on a.id = l.money_account_id left join users u on u.id = c.cashier_id "
        + "where c.created_at >= :f and c.created_at < :t "
        + "union all select coalesce(p.captured_at, p.created_at), 'IN', 'ONLINE_ORDER', 'Online order payment (' || p.provider || ')', coalesce(p.provider_ref, ''), "
        + "p.method, p.amount_paise, a.name, a.kind, '' from payment p left join money_account a on a.id = p.money_account_id "
        + "where p.status in ('CAPTURED','REFUNDED') and coalesce(p.captured_at, p.created_at) >= :f and coalesce(p.captured_at, p.created_at) < :t "
        + "union all select m.at, 'IN', 'OTHER_IN', case when m.note = '' then 'Money added' else m.note end, '', null, m.amount_paise, a.name, a.kind, "
        + "coalesce(u.name, u.mobile, '') from money_account_entry m join money_account a on a.id = m.money_account_id left join users u on u.id = m.created_by "
        + "where m.direction = 'IN' and m.source_type is null and m.at >= :f and m.at < :t "
        + "union all select r.created_at, 'OUT', 'REFUND', 'Refund ' || r.credit_note_no, coalesce(x.reference, ''), x.mode, x.amount_paise, a.name, a.kind, "
        + "coalesce(u.name, u.mobile, '') from pos_refund_payment x join pos_return r on r.id = x.return_id left join money_account a on a.id = x.money_account_id "
        + "left join users u on u.id = r.cashier_id where r.created_at >= :f and r.created_at < :t "
        + "union all select e.paid_at, 'OUT', 'EXPENSE', h.name || case when e.paid_to = '' then '' else ' - ' || e.paid_to end, e.reference, "
        + "case a.kind when 'CASH' then 'CASH' else 'BANK' end, e.amount_paise, a.name, a.kind, coalesce(u.name, u.mobile, '') "
        + "from expense e join expense_head h on h.id = e.head_id join money_account a on a.id = e.money_account_id left join users u on u.id = e.created_by "
        + "where e.voided_at is null and e.paid_at >= :f and e.paid_at < :t "
        + "union all select p.paid_at, 'OUT', 'SUPPLIER_PAYMENT', 'Supplier ' || pu.supplier_name, p.reference, p.mode, p.amount_paise, a.name, a.kind, "
        + "coalesce(u.name, u.mobile, '') from purchase_payment p join purchase pu on pu.id = p.purchase_id left join money_account a on a.id = p.money_account_id "
        + "left join users u on u.id = p.created_by where p.reference <> 'LEGACY' and p.paid_at >= :f and p.paid_at < :t "
        + "union all select m.at, 'OUT', 'OTHER_OUT', case when m.note = '' then 'Money taken out' else m.note end, '', null, m.amount_paise, a.name, a.kind, "
        + "coalesce(u.name, u.mobile, '') from money_account_entry m join money_account a on a.id = m.money_account_id left join users u on u.id = m.created_by "
        + "where m.direction = 'OUT' and m.source_type is null and m.at >= :f and m.at < :t"
        + ") d order by at, dir desc, cat";
    return jdbc.sql(sql).param("f", ts(from)).param("t", ts(to)).query((rs, i) -> new Entry(instant(rs, "at"), rs.getString("dir"), rs.getString("cat"),
        rs.getString("descr"), rs.getString("ref"), rs.getString("mode"), rs.getLong("amt"), rs.getString("acc"), rs.getString("acck"), rs.getString("by_name")))
        .list();
  }
}
