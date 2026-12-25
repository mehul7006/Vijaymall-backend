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
   * One line of the day report. {@code direction} IN or OUT; {@code category} SALE, CREDIT_REPAYMENT, ONLINE_ORDER, OTHER_IN, SUPPLIER_REFUND, REFUND,
   * EXPENSE, SUPPLIER_PAYMENT or OTHER_OUT; {@code mode} CASH, UPI, CARD, BANK... when known (for an expense, the paying account's kind: CASH, BANK, UPI,
   * CARD_TERMINAL or GATEWAY); {@code accountKind} of the money account (CASH, BANK...) when known.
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
   * Which shift a shop cash movement (made at {@code AT} by {@code BY}) belongs to, so that with two drawers open it is counted in one only: the shift
   * of the person who entered it when they had one open at that moment, otherwise the earliest shift open at that moment (the main drawer). A
   * movement made while no shift is open belongs to none.
   */
  private static String ownedBy(String at, String by) {
    return "(" + by + " = :cashier or (not exists (select 1 from pos_shift o where o.cashier_id = " + by + " and o.opened_at <= " + at
        + " and (o.closed_at is null or o.closed_at > " + at + ")) and :sid = (select o2.id from pos_shift o2 where o2.opened_at <= " + at
        + " and (o2.closed_at is null or o2.closed_at > " + at + ") order by o2.opened_at, o2.id limit 1)))";
  }

  /**
   * The shop's cash movements that belong to one shift's drawer in {@code [from, to)} (each counted in one shift only, see {@link #ownedBy}): cash
   * expenses (a cancelled one counts for nothing), supplier payments and supplier refunds through a CASH money account, and hand-entered OUT and IN
   * movements on one.
   */
  public record DrawerMoves(long expensesPaise, long supplierPaymentsPaise, long otherOutPaise, long supplierRefundsPaise, long otherInPaise) {
    /** Everything that left the drawer. */
    public long outPaise() { return expensesPaise + supplierPaymentsPaise + otherOutPaise; }

    /** Everything that came in other than bills and repayments. */
    public long inPaise() { return supplierRefundsPaise + otherInPaise; }
  }

  /** See {@link DrawerMoves}. */
  public DrawerMoves drawerMoves(UUID shiftId, UUID cashierId, Instant from, Instant to) {
    return jdbc.sql("select (select coalesce(sum(e.amount_paise), 0) from expense e join money_account a on a.id = e.money_account_id "
        + "where a.kind = 'CASH' and e.voided_at is null and e.paid_at >= :f and e.paid_at < :t and " + ownedBy("e.paid_at", "e.created_by") + ") ex, "
        + "(select coalesce(sum(p.amount_paise), 0) from purchase_payment p join money_account a on a.id = p.money_account_id "
        + "where a.kind = 'CASH' and p.reference <> 'LEGACY' and p.paid_at >= :f and p.paid_at < :t and " + ownedBy("p.paid_at", "p.created_by") + ") + (select coalesce(sum(v.amount_paise), 0) from party_voucher v join money_account a on a.id = v.money_account_id "
        + "where a.kind = 'CASH' and v.party_type = 'SUPPLIER' and v.direction = 'OUT' and v.at >= :f and v.at < :t and " + ownedBy("v.at", "v.created_by") + ") sp, "
        + "(select coalesce(sum(m.amount_paise), 0) from money_account_entry m join money_account a on a.id = m.money_account_id "
        + "where a.kind = 'CASH' and m.direction = 'OUT' and m.source_type is null and m.at >= :f and m.at < :t and " + ownedBy("m.at", "m.created_by") + ") + (select coalesce(sum(v.amount_paise), 0) from party_voucher v join money_account a on a.id = v.money_account_id "
        + "where a.kind = 'CASH' and v.party_type = 'CUSTOMER' and v.direction = 'OUT' and v.at >= :f and v.at < :t and " + ownedBy("v.at", "v.created_by") + ") oo, "
        + "(select coalesce(sum(r.amount_paise), 0) from supplier_refund r join money_account a on a.id = r.money_account_id "
        + "where a.kind = 'CASH' and r.received_at >= :f and r.received_at < :t and " + ownedBy("r.received_at", "r.created_by") + ") + (select coalesce(sum(v.amount_paise), 0) from party_voucher v join money_account a on a.id = v.money_account_id "
        + "where a.kind = 'CASH' and v.party_type = 'SUPPLIER' and v.direction = 'IN' and v.at >= :f and v.at < :t and " + ownedBy("v.at", "v.created_by") + ") sr, "
        + "(select coalesce(sum(m.amount_paise), 0) from money_account_entry m join money_account a on a.id = m.money_account_id "
        + "where a.kind = 'CASH' and m.direction = 'IN' and m.source_type is null and m.at >= :f and m.at < :t and " + ownedBy("m.at", "m.created_by") + ") + (select coalesce(sum(v.amount_paise), 0) from party_voucher v join money_account a on a.id = v.money_account_id "
        + "where a.kind = 'CASH' and v.party_type = 'CUSTOMER' and v.direction = 'IN' and v.at >= :f and v.at < :t and " + ownedBy("v.at", "v.created_by") + ") oi")
        .param("f", ts(from)).param("t", ts(to)).param("sid", shiftId).param("cashier", cashierId)
        .query((rs, i) -> new DrawerMoves(rs.getLong("ex"), rs.getLong("sp"), rs.getLong("oo"), rs.getLong("sr"), rs.getLong("oi"))).single();
  }

  /** Cash that left this shift's drawer in {@code [from, to)} other than refunds to customers; see {@link DrawerMoves}. */
  public long drawerCashOut(UUID shiftId, UUID cashierId, Instant from, Instant to) { return drawerMoves(shiftId, cashierId, from, to).outPaise(); }

  /** Cash that came into this shift's drawer in {@code [from, to)} other than bills and repayments; see {@link DrawerMoves}. */
  public long drawerOtherCashIn(UUID shiftId, UUID cashierId, Instant from, Instant to) { return drawerMoves(shiftId, cashierId, from, to).inPaise(); }

  /** How many bills a cashier made in {@code [from, to)} and their total value. */
  public record BillCount(long bills, long totalPaise) {}

  /** See {@link BillCount}. */
  public BillCount bills(UUID cashierId, Instant from, Instant to) {
    return jdbc.sql("select count(*) n, coalesce(sum(total_paise), 0) total from pos_sale where cashier_id = :c and created_at >= :f and created_at < :t")
        .param("c", cashierId).param("f", ts(from)).param("t", ts(to)).query((rs, i) -> new BillCount(rs.getLong("n"), rs.getLong("total"))).single();
  }

  /** The shifts that were open at some moment of {@code [from, to)} (also one opened the day before and closed this day), oldest first. */
  public List<ShiftRow> shifts(Instant from, Instant to) {
    return jdbc.sql("select h.id, h.cashier_id, coalesce(u.name, u.mobile, '') cashier_name, h.opened_at, h.opening_float_paise, h.opening_mode, "
        + "h.opening_adjustment_paise, h.previous_closing_paise, h.opening_note, h.closed_at, h.expected_cash_paise, h.counted_cash_paise, h.variance_paise, h.note "
        + "from pos_shift h left join users u on u.id = h.cashier_id where h.opened_at < :t and (h.closed_at is null or h.closed_at >= :f) "
        + "order by h.opened_at, h.id")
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
        + "where p.mode not in ('CREDIT', 'ADVANCE') and s.created_at >= :f and s.created_at < :t "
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
        + "left join users u on u.id = r.cashier_id where x.mode <> 'ADVANCE' and r.created_at >= :f and r.created_at < :t "
        + "union all select e.paid_at, 'OUT', 'EXPENSE', h.name || case when e.paid_to = '' then '' else ' - ' || e.paid_to end, e.reference, "
        + "a.kind, e.amount_paise, a.name, a.kind, coalesce(u.name, u.mobile, '') "
        + "from expense e join expense_head h on h.id = e.head_id join money_account a on a.id = e.money_account_id left join users u on u.id = e.created_by "
        + "where e.voided_at is null and e.paid_at >= :f and e.paid_at < :t "
        + "union all select p.paid_at, 'OUT', 'SUPPLIER_PAYMENT', 'Supplier ' || pu.supplier_name, p.reference, p.mode, p.amount_paise, a.name, a.kind, "
        + "coalesce(u.name, u.mobile, '') from purchase_payment p join purchase pu on pu.id = p.purchase_id left join money_account a on a.id = p.money_account_id "
        + "left join users u on u.id = p.created_by where p.reference <> 'LEGACY' and p.mode not in ('CREDIT_NOTE', 'ADVANCE') and p.paid_at >= :f and p.paid_at < :t "
        + "union all select r.received_at, 'IN', 'SUPPLIER_REFUND', 'Refund from ' || coalesce(sp.name, 'supplier'), r.reference, r.mode, r.amount_paise, "
        + "a.name, a.kind, coalesce(u.name, u.mobile, '') from supplier_refund r left join supplier sp on sp.id = r.supplier_id "
        + "left join money_account a on a.id = r.money_account_id left join users u on u.id = r.created_by "
        + "where r.received_at >= :f and r.received_at < :t "
        + "union all select v.at, v.direction, case when v.party_type = 'SUPPLIER' then case v.direction when 'IN' then 'SUPPLIER_REFUND' else 'SUPPLIER_PAYMENT' end "
        + "when v.direction = 'IN' then 'CREDIT_REPAYMENT' else 'OTHER_OUT' end, case when v.reversal_of is not null then 'Cancelled ' when v.direction = 'IN' then 'Received from ' "
        + "else 'Paid to ' end || coalesce(sp.name, nullif(cu.name, ''), 'Customer') || ' ' || v.voucher_no, v.reference, v.mode, v.amount_paise, a.name, a.kind, "
        + "coalesce(u.name, u.mobile, '') from party_voucher v left join supplier sp on sp.id = v.supplier_id left join users cu on cu.id = v.customer_id "
        + "left join money_account a on a.id = v.money_account_id left join users u on u.id = v.created_by where v.at >= :f and v.at < :t "
        + "union all select m.at, 'OUT', 'OTHER_OUT', case when m.note = '' then 'Money taken out' else m.note end, '', null, m.amount_paise, a.name, a.kind, "
        + "coalesce(u.name, u.mobile, '') from money_account_entry m join money_account a on a.id = m.money_account_id left join users u on u.id = m.created_by "
        + "where m.direction = 'OUT' and m.source_type is null and m.at >= :f and m.at < :t"
        + ") d order by at, dir desc, cat";
    return jdbc.sql(sql).param("f", ts(from)).param("t", ts(to)).query((rs, i) -> new Entry(instant(rs, "at"), rs.getString("dir"), rs.getString("cat"),
        rs.getString("descr"), rs.getString("ref"), rs.getString("mode"), rs.getLong("amt"), rs.getString("acc"), rs.getString("acck"), rs.getString("by_name")))
        .list();
  }
}
