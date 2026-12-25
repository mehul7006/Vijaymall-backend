package com.vijay.mall.party.infra;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.persistence.BoundedCount;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reads customer and supplier accounts as one list, and stores receipt and payment vouchers. In this module a balance above zero means the
 * party has to pay the shop (Debtor) and below zero the shop has to pay the party (Creditor), for customers and suppliers alike.
 */
@Repository
public class PartyRepository {
  /** One account. {@code pendingPaise} is what its bills still need, {@code advancePaise} money paid ahead that no bill has used. */
  public record Party(String type, UUID id, String name, String mobile, String address, String gstin, boolean unregistered, long balancePaise,
                      long pendingPaise, long advancePaise, Instant lastAt) {}

  /** The accounts that owe the shop and the ones it owes. */
  public record Totals(long debtorPaise, long debtors, long creditorPaise, long creditors) {}

  /** A voucher. {@code cancelledAt} is set when it was cancelled, {@code reversalOf} on the entry that cancelled another one. */
  public record Voucher(UUID id, String voucherNo, String partyType, UUID partyId, String partyName, String partyMobile, String direction, long amountPaise,
                        String mode, String reference, UUID moneyAccountId, String accountName, String note, Instant at, UUID reversalOf, Instant cancelledAt,
                        String cancelledBy, String cancelReason, String createdBy, Instant createdAt) {}

  /** A bill a voucher was adjusted against. */
  public record VoucherBill(UUID billId, String billNo, long amountPaise) {}

  /** A bill with money still to be received or paid. */
  public record PendingBill(String partyType, UUID partyId, String partyName, String partyMobile, UUID billId, String billNo, LocalDate date, LocalDate dueDate,
                            long totalPaise, long pendingPaise) {}

  /** One line of a party's account; {@code debitPaise} raises what the party has to pay, {@code creditPaise} lowers it. */
  @io.swagger.v3.oas.annotations.media.Schema(name = "PartyLedgerRow")
  public record LedgerRow(LocalDate date, Instant at, String kind, UUID refId, String refNo, String mode, String note, long debitPaise, long creditPaise,
                          long balancePaise) {}

  /** One movement of the daily received and payment report. */
  public record Movement(Instant at, String direction, String partyType, String partyName, String refNo, String source, String mode, long amountPaise,
                         String byName, boolean cancelled) {}

  private static final String PARTIES = """
      (select 'CUSTOMER' as type, u.id, coalesce(nullif(u.name, ''), 'Customer') as name, coalesce(u.mobile, '') as mobile, u.party_address as address,
         '' as gstin, false as unregistered, coalesce(a.balance_paise, 0) as balance, coalesce(p.pending, 0) as pending,
         greatest(0, coalesce(p.pending, 0) - coalesce(a.balance_paise, 0)) as advance, a.updated_at as last_at
       from users u left join credit_account a on a.user_id = u.id
       left join (select customer_id, sum(pending_paise) as pending from pos_sale where pending_paise > 0 group by customer_id) p on p.customer_id = u.id
       where u.role = 'CUSTOMER'
       union all
       select 'SUPPLIER', s.id, s.name, s.phone, s.address, s.gstin, s.unregistered, -(coalesce(d.due, 0) + s.account_paise), coalesce(d.pending, 0),
         greatest(0, -s.account_paise) + coalesce(d.credit, 0), greatest(d.last_at, s.updated_at)
       from supplier s left join (select supplier_id, sum(due_paise) as due, coalesce(sum(due_paise) filter (where due_paise > 0), 0) as pending,
         coalesce(sum(-due_paise) filter (where due_paise < 0), 0) as credit, max(created_at) as last_at from purchase group by supplier_id) d on d.supplier_id = s.id) x""";

  private static final String VOUCHER = """
      select v.*, coalesce(s.name, nullif(u.name, ''), 'Customer') as party_name, coalesce(s.phone, u.mobile, '') as party_mobile, a.name as account_name,
        coalesce(nullif(cb.name, ''), cb.email, '') as created_name, coalesce(nullif(xb.name, ''), xb.email, '') as cancelled_name
      from party_voucher v left join users u on u.id = v.customer_id left join supplier s on s.id = v.supplier_id
      left join money_account a on a.id = v.money_account_id left join users cb on cb.id = v.created_by left join users xb on xb.id = v.cancelled_by""";

  private final JdbcClient jdbc;

  PartyRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  private static OffsetDateTime ts(Instant t) { return OffsetDateTime.ofInstant(t, ZoneOffset.UTC); }

  private static Instant instant(ResultSet r, String c) throws SQLException {
    OffsetDateTime t = r.getObject(c, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  private static Party party(ResultSet r, int i) throws SQLException {
    return new Party(r.getString("type"), r.getObject("id", UUID.class), r.getString("name"), r.getString("mobile"), r.getString("address"),
        r.getString("gstin"), r.getBoolean("unregistered"), r.getLong("balance"), r.getLong("pending"), r.getLong("advance"), instant(r, "last_at"));
  }

  /**
   * Accounts, biggest balance first (by name when every standing is asked for).
   *
   * @param type CUSTOMER, SUPPLIER or null for both
   * @param standing DEBTOR, CREDITOR, ADVANCE (money ahead not used yet) or null
   * @param like lower-case pattern for the name, mobile or GSTIN, or null
   */
  public Page<Party> page(String type, String standing, String like, int page, int size) {
    String where = " where (cast(:type as text) is null or x.type = :type) and (cast(:q as text) is null or lower(x.name) like :q or x.mobile like :q or lower(x.gstin) like :q)"
        + switch (standing == null ? "" : standing) {
          case "DEBTOR" -> " and x.balance > 0";
          case "CREDITOR" -> " and x.balance < 0";
          case "ADVANCE" -> " and x.advance > 0";
          default -> "";
        };
    String order = standing == null ? " order by lower(x.name), x.id" : "ADVANCE".equals(standing) ? " order by x.advance desc, x.id" : " order by abs(x.balance) desc, x.id";
    List<Party> rows = jdbc.sql("select * from " + PARTIES + where + order + " limit :n offset :o").param("type", type, Types.VARCHAR).param("q", like, Types.VARCHAR)
        .param("n", size + 1).param("o", (long) page * size).query(PartyRepository::party).list();
    return BoundedCount.assemble(rows, page, size, () -> jdbc.sql("select count(*) from (select 1 from " + PARTIES + where + " limit " + (BoundedCount.CAP + 1) + ") c")
        .param("type", type, Types.VARCHAR).param("q", like, Types.VARCHAR).query(Long.class).single());
  }

  /** What all debtors owe and all creditors are owed. */
  public Totals totals(String type) {
    return jdbc.sql("select coalesce(sum(balance) filter (where balance > 0), 0) d, count(*) filter (where balance > 0) dn, "
        + "coalesce(sum(-balance) filter (where balance < 0), 0) c, count(*) filter (where balance < 0) cn from " + PARTIES
        + " where cast(:type as text) is null or x.type = :type").param("type", type, Types.VARCHAR)
        .query((r, i) -> new Totals(r.getLong("d"), r.getLong("dn"), r.getLong("c"), r.getLong("cn"))).single();
  }

  /** One account. */
  public Optional<Party> find(String type, UUID id) {
    return jdbc.sql("select * from " + PARTIES + " where x.type = :t and x.id = :id").param("t", type).param("id", id).query(PartyRepository::party).optional();
  }

  /** Stores the name and address of a customer. */
  public void saveCustomer(UUID id, String name, String address, Instant now) {
    jdbc.sql("update users set name = :n, party_address = :a, updated_at = :at where id = :id").param("n", name).param("a", address).param("at", ts(now)).param("id", id).update();
  }

  /** Bills still pending, oldest first, at most {@code limit}; {@code type} and {@code id} may be null for every party. */
  public List<PendingBill> pending(String type, UUID id, int limit) {
    return jdbc.sql("""
        select * from (
          select 'CUSTOMER' as type, u.id as party_id, coalesce(nullif(u.name, ''), 'Customer') as name, coalesce(u.mobile, '') as mobile, s.id as bill_id,
            s.invoice_no as bill_no, (s.created_at at time zone 'Asia/Kolkata')::date as d, null::date as due_date, s.total_paise as total, s.pending_paise as pending, s.created_at as at
          from pos_sale s join users u on u.id = s.customer_id where s.pending_paise > 0
          union all
          select 'SUPPLIER', s.id, s.name, s.phone, p.id, p.invoice_no, p.invoice_date, p.due_date, p.total_cost_paise, p.due_paise, p.created_at
          from purchase p join supplier s on s.id = p.supplier_id where p.due_paise > 0) x
        where (cast(:t as text) is null or x.type = :t) and (cast(:id as uuid) is null or x.party_id = :id) order by x.d, x.at, x.bill_id limit :n""")
        .param("t", type, Types.VARCHAR).param("id", id, Types.OTHER).param("n", limit)
        .query((r, i) -> new PendingBill(r.getString("type"), r.getObject("party_id", UUID.class), r.getString("name"), r.getString("mobile"),
            r.getObject("bill_id", UUID.class), r.getString("bill_no"), r.getObject("d", LocalDate.class), r.getObject("due_date", LocalDate.class),
            r.getLong("total"), r.getLong("pending"))).list();
  }

  // ---------- ledger ----------
  /**
   * A customer's bills with what was paid on the spot, returns with what was paid out, and every other line of the account. The two sides of
   * a line differ by exactly what the line moved in {@code credit_ledger}, so the running balance ends at the account's balance.
   */
  private static final String CUSTOMER_EVENTS = """
      select s.created_at as at, 'BILL' as kind, s.id as ref_id, s.invoice_no as ref_no, coalesce((select string_agg(p.mode, ' + ' order by p.mode) from pos_payment p where p.sale_id = s.id), '') as mode,
        '' as note, s.total_paise as debit, s.total_paise - coalesce((select sum(l.delta_paise) from credit_ledger l where l.sale_id = s.id and l.kind in ('SALE', 'ADVANCE_USED')), 0) as credit, 1 as rank
      from pos_sale s where s.customer_id = :id
      union all
      select rt.created_at, 'RETURN', rt.id, rt.credit_note_no, coalesce((select string_agg(x.mode, ' + ' order by x.mode) from pos_refund_payment x where x.return_id = rt.id), ''), rt.reason,
        rt.refund_paise + coalesce((select sum(l.delta_paise) from credit_ledger l where l.return_id = rt.id), 0), rt.refund_paise, 2
      from pos_return rt join pos_sale s on s.id = rt.sale_id where s.customer_id = :id
      union all
      select coalesce(v.at, l.created_at), l.kind, coalesce(l.voucher_id, l.payment_id, l.id), coalesce(l.ref_no, ''), coalesce(v.mode, ''), l.note,
        greatest(l.delta_paise, 0), greatest(-l.delta_paise, 0), 3
      from credit_ledger l left join party_voucher v on v.id = l.voucher_id where l.user_id = :id and l.kind not in ('SALE', 'ADVANCE_USED', 'RETURN', 'RETURN_ADVANCE')""";

  /** A supplier's purchases, payments, debit notes, refunds and vouchers. Paying a bill from an advance or a debit note moves nothing and is left out. */
  private static final String SUPPLIER_EVENTS = """
      select p.created_at as at, 'PURCHASE' as kind, p.id as ref_id, p.invoice_no as ref_no, '' as mode, p.note as note, 0::bigint as debit, p.total_cost_paise as credit, 1 as rank
      from purchase p where p.supplier_id = :id
      union all
      select pp.paid_at, 'BILL_PAYMENT', p.id, p.invoice_no, pp.mode, pp.reference, pp.amount_paise, 0, 2
      from purchase_payment pp join purchase p on p.id = pp.purchase_id where p.supplier_id = :id and pp.mode not in ('CREDIT_NOTE', 'ADVANCE')
      union all
      select r.created_at, 'PURCHASE_RETURN', p.id, r.note_no, '', r.reason, r.total_paise, 0, 3
      from purchase_return r join purchase p on p.id = r.purchase_id where p.supplier_id = :id
      union all
      select f.received_at, 'SUPPLIER_REFUND', f.id, f.reference, f.mode, '', 0, f.amount_paise, 4 from supplier_refund f where f.supplier_id = :id
      union all
      select v.at, case when v.reversal_of is not null then 'REVERSAL' when v.direction = 'IN' then 'RECEIVED' else 'PAID_OUT' end, v.id, v.voucher_no, v.mode, v.note,
        case when v.direction = 'OUT' then v.amount_paise else 0 end, case when v.direction = 'IN' then v.amount_paise else 0 end, 5
      from party_voucher v where v.supplier_id = :id
      union all
      select e.created_at, e.kind, e.id, '', '', e.note, greatest(-e.delta_paise, 0), greatest(e.delta_paise, 0), 0
      from supplier_account_entry e where e.supplier_id = :id and e.kind in ('OPENING', 'ADJUST')""";

  private static String events(String type) { return "CUSTOMER".equals(type) ? CUSTOMER_EVENTS : SUPPLIER_EVENTS; }

  /** The balance before {@code from}. */
  public long opening(String type, UUID id, Instant from) {
    return jdbc.sql("select coalesce(sum(e.debit - e.credit), 0) from (" + events(type) + ") e where e.at < :f").param("id", id).param("f", ts(from))
        .query(Long.class).single();
  }

  /** The lines in {@code [from, to)}, oldest first, with the running balance; at most {@code limit}. */
  public List<LedgerRow> ledger(String type, UUID id, Instant from, Instant to, long opening, int limit) {
    return jdbc.sql("select e.*, (e.at at time zone 'Asia/Kolkata')::date as d, cast(:o as bigint) + sum(e.debit - e.credit) over (order by e.at, e.rank, e.ref_id rows unbounded preceding) as balance "
        + "from (" + events(type) + ") e where e.at >= :f and e.at < :t order by e.at, e.rank, e.ref_id limit :n").param("id", id).param("o", opening)
        .param("f", ts(from)).param("t", ts(to)).param("n", limit)
        .query((r, i) -> new LedgerRow(r.getObject("d", LocalDate.class), instant(r, "at"), r.getString("kind"), r.getObject("ref_id", UUID.class),
            r.getString("ref_no"), r.getString("mode"), r.getString("note"), r.getLong("debit"), r.getLong("credit"), r.getLong("balance"))).list();
  }

  // ---------- vouchers ----------
  /** Stores a voucher. */
  public void insert(UUID id, String no, String idemKey, String partyType, UUID partyId, String direction, long amount, String mode, String reference,
                     UUID account, String note, Instant at, UUID reversalOf, UUID actor, Instant now) {
    boolean customer = "CUSTOMER".equals(partyType);
    jdbc.sql("""
        insert into party_voucher (id, voucher_no, idem_key, party_type, customer_id, supplier_id, direction, amount_paise, mode, reference, money_account_id, note, at,
          reversal_of, created_by, created_at)
        values (:id, :no, :idem, :type, :customer, :supplier, :dir, :amount, :mode, :ref, :account, :note, :at, :rev, :by, :now)""")
        .param("id", id).param("no", no).param("idem", idemKey, Types.VARCHAR).param("type", partyType).param("customer", customer ? partyId : null, Types.OTHER)
        .param("supplier", customer ? null : partyId, Types.OTHER).param("dir", direction).param("amount", amount).param("mode", mode).param("ref", reference)
        .param("account", account, Types.OTHER).param("note", note).param("at", ts(at)).param("rev", reversalOf, Types.OTHER).param("by", actor).param("now", ts(now)).update();
  }

  /** Records that a voucher paid part of a bill. */
  public void insertBill(UUID voucherId, String partyType, UUID billId, long amount) {
    boolean customer = "CUSTOMER".equals(partyType);
    jdbc.sql("insert into party_voucher_bill (id, voucher_id, sale_id, purchase_id, amount_paise) values (:id, :v, :s, :p, :a)").param("id", UUID.randomUUID())
        .param("v", voucherId).param("s", customer ? billId : null, Types.OTHER).param("p", customer ? null : billId, Types.OTHER).param("a", amount).update();
  }

  private static Voucher voucher(ResultSet r, int i) throws SQLException {
    UUID customer = r.getObject("customer_id", UUID.class);
    return new Voucher(r.getObject("id", UUID.class), r.getString("voucher_no"), r.getString("party_type"), customer != null ? customer : r.getObject("supplier_id", UUID.class),
        r.getString("party_name"), r.getString("party_mobile"), r.getString("direction"), r.getLong("amount_paise"), r.getString("mode"), r.getString("reference"),
        r.getObject("money_account_id", UUID.class), r.getString("account_name"), r.getString("note"), instant(r, "at"), r.getObject("reversal_of", UUID.class),
        instant(r, "cancelled_at"), r.getString("cancelled_name"), r.getString("cancel_reason"), r.getString("created_name"), instant(r, "created_at"));
  }

  /** One voucher. */
  public Optional<Voucher> voucher(UUID id) { return jdbc.sql(VOUCHER + " where v.id = :id").param("id", id).query(PartyRepository::voucher).optional(); }

  /** The bills a voucher was adjusted against. */
  public List<VoucherBill> bills(UUID voucherId) {
    return jdbc.sql("""
        select coalesce(b.sale_id, b.purchase_id) as bill_id, coalesce(s.invoice_no, p.invoice_no) as bill_no, b.amount_paise from party_voucher_bill b
        left join pos_sale s on s.id = b.sale_id left join purchase p on p.id = b.purchase_id where b.voucher_id = :v order by 2""").param("v", voucherId)
        .query((r, i) -> new VoucherBill(r.getObject("bill_id", UUID.class), r.getString("bill_no"), r.getLong("amount_paise"))).list();
  }

  /** Marks a voucher cancelled; false when it already was (or is itself a cancellation). */
  public boolean markCancelled(UUID id, UUID actor, String reason, Instant now) {
    return jdbc.sql("update party_voucher set cancelled_at = :at, cancelled_by = :by, cancel_reason = :r where id = :id and cancelled_at is null and reversal_of is null")
        .param("at", ts(now)).param("by", actor).param("r", reason).param("id", id).update() == 1;
  }

  /** Every receipt from and payment to customers and suppliers in {@code [from, to)} outside the till's bills, oldest first. */
  public List<Movement> movements(Instant from, Instant to, int limit) {
    return jdbc.sql("""
        select * from (
          select v.at, v.direction as dir, v.party_type as type, coalesce(s.name, nullif(u.name, ''), 'Customer') as name, v.voucher_no as ref, 'VOUCHER' as src, v.mode, v.amount_paise as amt,
            coalesce(nullif(b.name, ''), b.email, '') as by_name, v.cancelled_at is not null or v.reversal_of is not null as cancelled
          from party_voucher v left join users u on u.id = v.customer_id left join supplier s on s.id = v.supplier_id left join users b on b.id = v.created_by
          union all
          select c.created_at, 'IN', 'CUSTOMER', coalesce(nullif(u.name, ''), 'Customer'), c.receipt_no, 'UDHAR', l.mode, l.amount_paise, coalesce(nullif(b.name, ''), b.email, ''), false
          from credit_payment c join credit_payment_line l on l.payment_id = c.id left join users u on u.id = c.user_id left join users b on b.id = c.cashier_id
          union all
          select p.paid_at, 'OUT', 'SUPPLIER', pu.supplier_name, pu.invoice_no, 'PURCHASE', p.mode, p.amount_paise, coalesce(nullif(b.name, ''), b.email, ''), false
          from purchase_payment p join purchase pu on pu.id = p.purchase_id left join users b on b.id = p.created_by
          where p.mode not in ('CREDIT_NOTE', 'ADVANCE') and p.reference <> 'LEGACY'
          union all
          select f.received_at, 'IN', 'SUPPLIER', s.name, f.reference, 'SUPPLIER_REFUND', f.mode, f.amount_paise, coalesce(nullif(b.name, ''), b.email, ''), false
          from supplier_refund f join supplier s on s.id = f.supplier_id left join users b on b.id = f.created_by) m
        where m.at >= :f and m.at < :t order by m.at, m.ref limit :n""").param("f", ts(from)).param("t", ts(to)).param("n", limit)
        .query((r, i) -> new Movement(instant(r, "at"), r.getString("dir"), r.getString("type"), r.getString("name"), r.getString("ref"), r.getString("src"),
            r.getString("mode"), r.getLong("amt"), r.getString("by_name"), r.getBoolean("cancelled"))).list();
  }
}
