package com.vijay.mall.report.app;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.export.ReportDoc;
import com.vijay.mall.common.export.ReportExports;
import com.vijay.mall.common.xlsx.XlsxSheet;
import com.vijay.mall.common.xlsx.XlsxSheet.Style;
import com.vijay.mall.payment.app.BankStatementService;
import com.vijay.mall.payment.app.MoneyAccountService;
import com.vijay.mall.pos.app.ShopService;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The day book (rojmel): every rupee that came in and went out of the cash counter and the bank in a period. Money in is listed bill by bill
 * (counter bills, online orders, udhar received, supplier refunds); money out is listed payment by payment (suppliers, expenses, refunds to
 * customers). Cash is the CASH mode (or a CASH account); everything else (UPI, card, bank transfer, cheque, online) is bank. Udhar sold on a bill is
 * shown on the bill but is not money received.
 */
@Service
public class DayBookService {
  private static final ZoneId SHOP = ZoneId.of("Asia/Kolkata");

  private final JdbcClient jdbc;
  private final ShopService shop;
  private final Clock clock;
  private MoneyAccountService accounts;

  private BankStatementService statements;

  /** Writes the all-bank statement as PDF or Excel. */
  @org.springframework.beans.factory.annotation.Autowired
  void setStatements(BankStatementService statements) { this.statements = statements; }

  /** Posts the balance corrections of {@link #setOpening}. */
  @org.springframework.beans.factory.annotation.Autowired
  void setAccounts(MoneyAccountService accounts) { this.accounts = accounts; }

  /** Creates the service. */
  public DayBookService(JdbcClient jdbc, ShopService shop, Clock clock) {
    this.jdbc = jdbc;
    this.shop = shop;
    this.clock = clock;
  }

  /**
   * One line of the day book.
   *
   * @param kind COUNTER_BILL, ONLINE_ORDER, UDHAR_RECEIVED, SUPPLIER_REFUND, OTHER_IN (money in); SUPPLIER, EXPENSE, COUNTER_REFUND, ONLINE_REFUND,
   *             OTHER_OUT (money out)
   * @param ref the bill, order, receipt or supplier invoice number
   * @param party customer, supplier or who was paid
   * @param head what it was for: the expense type, "Supplier payment", "Counter bill"...
   * @param how how it was paid, such as "Cash 100.00 + UPI 50.00"
   * @param udharPaise on a counter bill, the part sold on udhar (not received)
   */
  @Schema(name = "DayBookLine")
  public record Line(Instant at, String kind, String ref, String party, String head, String how, long cashPaise, long bankPaise, long udharPaise) {}

  /** A total for one supplier, expense type or kind of receipt. */
  @Schema(name = "DayBookGroup")
  public record Group(String name, int count, long cashPaise, long bankPaise, long totalPaise) {}

  /**
   * The totals of the period; net = received minus paid. Opening is everything received minus everything paid before the first day (the
   * closing of the day before), closing = opening + net, so one day's closing is the next day's opening.
   */
  @Schema(name = "DayBookTotals")
  public record Totals(long openingCashPaise, long openingBankPaise, long receivedCashPaise, long receivedBankPaise, long udharGivenPaise,
                       long paidCashPaise, long paidBankPaise, long netCashPaise, long netBankPaise, long closingCashPaise, long closingBankPaise) {}

  /** The day book of {@code from}..{@code to}, both days included, India time. */
  @Schema(name = "DayBook")
  public record DayBook(String shopName, LocalDate from, LocalDate to, List<Line> receipts, List<Line> payments, List<Group> receiptsByKind,
                        List<Group> suppliers, List<Group> expenses, Totals totals) {}

  /** Today in shop time. */
  public LocalDate today() { return LocalDate.now(clock.withZone(SHOP)); }

  /** The day book; default today. At most 366 days. */
  @Transactional(readOnly = true)
  public DayBook report(LocalDate from, LocalDate to) {
    LocalDate t = to == null ? (from == null ? today() : from) : to;
    LocalDate f = from == null ? t : from;
    if (t.isBefore(f)) throw ApiException.validation("to", "must not be before the from date");
    if (ChronoUnit.DAYS.between(f, t) > 366) throw ApiException.validation("to", "at most one year after the from date");
    Timestamp a = Timestamp.from(f.atStartOfDay(SHOP).toInstant());
    Timestamp b = Timestamp.from(t.plusDays(1).atStartOfDay(SHOP).toInstant());
    List<Line> in = new ArrayList<>(), out = new ArrayList<>();
    collect(a, b, in, out);
    in.sort(Comparator.comparing(Line::at).thenComparing(Line::ref));
    out.sort(Comparator.comparing(Line::at).thenComparing(Line::ref));

    // the opening: the same movements, from the very first one up to the first day
    List<Line> before = new ArrayList<>(), beforeOut = new ArrayList<>();
    collect(Timestamp.from(Instant.EPOCH), a, before, beforeOut);
    long oc = 0, ob = 0;
    for (Line l : before) { oc += l.cashPaise(); ob += l.bankPaise(); }
    for (Line l : beforeOut) { oc -= l.cashPaise(); ob -= l.bankPaise(); }

    long rc = 0, rb = 0, ud = 0, pc = 0, pb = 0;
    for (Line l : in) { rc += l.cashPaise(); rb += l.bankPaise(); ud += l.udharPaise(); }
    for (Line l : out) { pc += l.cashPaise(); pb += l.bankPaise(); }
    return new DayBook(shop.get().shopName(), f, t, in, out, group(in, Line::head), group(only(out, "SUPPLIER"), Line::party),
        group(only(out, "EXPENSE"), Line::head),
        new Totals(oc, ob, rc, rb, ud, pc, pb, rc - pc, rb - pb, oc + rc - pc, ob + rb - pb));
  }

  /**
   * Changes the opening cash and / or bank balance of {@code date} (today when null) to the real figures (the money counted in the drawer,
   * the bank passbook). The difference is posted as an "Opening balance changed" entry just before the day starts, on the cash drawer for
   * cash and on {@code bankAccountId} (or the first bank account) for bank; so the day before closes at the new figure and every later day
   * moves with it. A null figure is left as it is.
   * @return the day book of that day
   * @throws ApiException 400 for a future date, an amount out of range or no account to post to
   */
  @Transactional
  public DayBook setOpening(UUID actor, LocalDate date, Long cashPaise, Long bankPaise, UUID bankAccountId, String note) {
    LocalDate d = date == null ? today() : date;
    if (d.isAfter(today())) throw ApiException.validation("date", "must not be in the future");
    String extra = note == null ? "" : note.strip();
    if (extra.length() > 120) throw ApiException.validation("note", "at most 120 characters");
    Totals now = report(d, d).totals();
    Instant at = d.atStartOfDay(SHOP).toInstant().minusSeconds(1);
    String day = ReportExports.day(d);
    if (cashPaise != null && cashPaise != now.openingCashPaise()) {
      UUID cash = jdbc.sql("select id from money_account where active and kind = 'CASH' order by created_at, id limit 1").query(UUID.class).optional()
          .orElseThrow(() -> ApiException.validation("cashPaise", "add a cash account first"));
      post(actor, cash, cashPaise - now.openingCashPaise(), "Cash opening of " + day + " set to Rs " + rupees(cashPaise), extra, at);
    }
    if (bankPaise != null && bankPaise != now.openingBankPaise()) {
      UUID bank = bankAccountId != null
          ? jdbc.sql("select id from money_account where id = :id and active and kind = 'BANK'").param("id", bankAccountId).query(UUID.class).optional()
              .orElseThrow(() -> ApiException.validation("bankAccountId", "must be an active bank account"))
          : jdbc.sql("select id from money_account where active and kind = 'BANK' order by created_at, id limit 1").query(UUID.class).optional()
              .orElseThrow(() -> ApiException.validation("bankPaise", "add a bank account first (Bank and settlements)"));
      post(actor, bank, bankPaise - now.openingBankPaise(), "Bank opening of " + day + " set to Rs " + rupees(bankPaise), extra, at);
    }
    return report(d, d);
  }

  /**
   * All the shop's bank money as one passbook: exactly the bank side of the day book (UPI, card and online receipts, udhar received by
   * UPI or bank, supplier payments and expenses paid by bank, refunds, bank entries), day by day with the opening, running balance and
   * closing. Whichever UPI QR, card machine or bank account a payment was tagged to, it shows here, so the totals match the day book.
   */
  public BankStatementService.Statement bankStatement(LocalDate from, LocalDate to) {
    DayBook d = report(from, to);
    record Move(Line l, boolean credit) {}
    List<Move> moves = new ArrayList<>();
    for (Line l : d.receipts()) if (l.bankPaise() != 0) moves.add(new Move(l, l.bankPaise() > 0));
    for (Line l : d.payments()) if (l.bankPaise() != 0) moves.add(new Move(l, l.bankPaise() < 0));
    moves.sort(Comparator.comparing((Move m) -> m.l().at()).thenComparing(m -> m.l().ref()));
    long balance = d.totals().openingBankPaise(), totalIn = 0, totalOut = 0;
    List<BankStatementService.Day> days = new ArrayList<>();
    int i = 0;
    for (LocalDate day = d.from(); !day.isAfter(d.to()); day = day.plusDays(1)) {
      Instant end = day.plusDays(1).atStartOfDay(SHOP).toInstant();
      long open = balance, in = 0, out = 0;
      List<BankStatementService.Line> lines = new ArrayList<>();
      while (i < moves.size() && moves.get(i).l().at().isBefore(end)) {
        Move m = moves.get(i++);
        long amt = Math.abs(m.l().bankPaise());
        if (m.credit()) { in += amt; balance += amt; }
        else { out += amt; balance -= amt; }
        lines.add(new BankStatementService.Line(m.l().at(), m.l().kind(), m.l().kind(), particulars(m.l()), m.credit() ? amt : 0, m.credit() ? 0 : amt, balance));
      }
      totalIn += in;
      totalOut += out;
      days.add(new BankStatementService.Day(day, open, in, out, balance, lines));
    }
    return new BankStatementService.Statement(null, "All bank money (UPI, card, online, bank)", "ALL_BANK", "", d.from(), d.to(),
        d.totals().openingBankPaise(), totalIn, totalOut, balance, days, false);
  }

  /** The all-bank statement as a PDF or Excel report. */
  public ReportDoc bankStatementDocument(BankStatementService.Statement s) { return statements.document(s); }

  private static String particulars(Line l) {
    String what = switch (l.kind()) {
      case "COUNTER_BILL" -> "Counter bill";
      case "ONLINE_ORDER" -> "Online order";
      case "UDHAR_RECEIVED" -> "Udhar received";
      case "SUPPLIER_REFUND" -> "Refund from supplier";
      case "SUPPLIER" -> "Paid to supplier";
      case "EXPENSE" -> "Expense: " + l.head();
      case "COUNTER_REFUND", "ONLINE_REFUND" -> "Refund to customer";
      case "BALANCE_CORRECTION" -> "Opening balance changed";
      default -> l.head();
    };
    List<String> parts = new ArrayList<>();
    for (String p : new String[] {what, l.ref(), l.party(), l.how()}) if (p != null && !p.isBlank()) parts.add(p.strip());
    return String.join(" · ", parts);
  }

  private void post(UUID actor, UUID account, long diff, String text, String extra, Instant at) {
    if (Math.abs(diff) > MoneyAccountService.MAX_ENTRY_PAISE) throw ApiException.validation("amount", "too large");
    accounts.addEntry(actor, account, diff > 0 ? "IN" : "OUT", Math.abs(diff), at, extra.isEmpty() ? text : text + " - " + extra, "BALANCE_CORRECTION");
  }

  private static String rupees(long paise) {
    long a = Math.abs(paise);
    return (paise < 0 ? "-" : "") + a / 100 + "." + String.format("%02d", a % 100);
  }

  /** Every movement in {@code [a, b)}: money in to {@code in}, money out to {@code out}. */
  private void collect(Timestamp a, Timestamp b, List<Line> in, List<Line> out) {
    in.addAll(query("""
        select s.created_at at, s.invoice_no ref,
               coalesce(nullif(u.name, ''), case when length(s.customer_mobile) >= 4 then 'xxxxxx' || right(s.customer_mobile, 4) end, 'Walk-in customer') party,
               coalesce(sum(pp.amount_paise) filter (where pp.mode = 'CASH'), 0) cash,
               coalesce(sum(pp.amount_paise) filter (where pp.mode = 'UPI'), 0) upi,
               coalesce(sum(pp.amount_paise) filter (where pp.mode = 'CARD'), 0) card,
               coalesce(sum(pp.amount_paise) filter (where pp.mode = 'CREDIT'), 0) udhar,
               coalesce(sum(pp.amount_paise) filter (where pp.mode = 'ADVANCE'), 0) advance
        from pos_sale s join pos_payment pp on pp.sale_id = s.id left join users u on u.id = s.customer_id
        where s.created_at >= :a and s.created_at < :b group by s.id, u.name""", a, b,
        r -> withAdvance(splitLine(r, "COUNTER_BILL", "Counter bill"), r.getLong("advance"))));
    in.addAll(query("""
        select d.at, o.order_no ref, coalesce(nullif(u.name, ''), 'Online customer') party, o.total_paise amt
        from orders o join (select order_id, min(created_at) at from order_status_history where to_status in ('DELIVERED', 'PICKED_UP') group by order_id) d
          on d.order_id = o.id left join users u on u.id = o.user_id
        where o.payment_method = 'COD' and o.total_paise > 0 and d.at >= :a and d.at < :b""", a, b,
        r -> line(r, "ONLINE_ORDER", "Online order, cash on delivery", "Cash", true)));
    in.addAll(query("""
        select p.captured_at at, o.order_no ref, coalesce(nullif(u.name, ''), 'Online customer') party, p.amount_paise amt
        from payment p join orders o on o.id = p.order_id left join users u on u.id = o.user_id
        where p.status in ('CAPTURED', 'REFUNDED') and p.provider <> 'cod' and o.payment_method <> 'COD' and p.captured_at >= :a and p.captured_at < :b""", a, b,
        r -> line(r, "ONLINE_ORDER", "Online order, paid online", "Online", false)));
    in.addAll(query("""
        select c.created_at at, c.receipt_no ref, coalesce(nullif(u.name, ''), 'Customer') party,
               coalesce(sum(l.amount_paise) filter (where l.mode = 'CASH'), 0) cash,
               coalesce(sum(l.amount_paise) filter (where l.mode = 'UPI'), 0) upi,
               coalesce(sum(l.amount_paise) filter (where l.mode = 'CARD'), 0) card, 0 udhar
        from credit_payment c join credit_payment_line l on l.payment_id = c.id left join users u on u.id = c.user_id
        where c.created_at >= :a and c.created_at < :b group by c.id, u.name""", a, b,
        r -> splitLine(r, "UDHAR_RECEIVED", "Udhar received")));
    in.addAll(query("""
        select f.received_at at, f.reference ref, s.name party, f.amount_paise amt, f.mode
        from supplier_refund f join supplier s on s.id = f.supplier_id where f.received_at >= :a and f.received_at < :b""", a, b,
        r -> modeLine(r, "SUPPLIER_REFUND", "Refund from supplier")));
    in.addAll(vouchers("IN", a, b));
    in.addAll(manual("IN", a, b));
    out.addAll(query("""
        select p.paid_at at, pu.invoice_no ref, pu.supplier_name party, p.amount_paise amt, p.mode, p.reference
        from purchase_payment p join purchase pu on pu.id = p.purchase_id
        where p.mode not in ('CREDIT_NOTE', 'ADVANCE') and p.reference <> 'LEGACY' and p.paid_at >= :a and p.paid_at < :b""", a, b,
        r -> modeLine(r, "SUPPLIER", "Supplier payment")));
    out.addAll(vouchers("OUT", a, b));
    out.addAll(query("""
        select e.paid_at at, e.reference ref, coalesce(nullif(e.paid_to, ''), ps.name, '') party, h.name head, e.amount_paise amt, ma.kind, ma.name account
        from expense e join expense_head h on h.id = e.head_id join money_account ma on ma.id = e.money_account_id
        left join payroll_staff ps on ps.id = e.staff_id
        where e.voided_at is null and e.paid_at >= :a and e.paid_at < :b""", a, b, r -> {
          boolean cash = "CASH".equals(r.getString("kind"));
          long amt = r.getLong("amt");
          return new Line(r.getTimestamp("at").toInstant(), "EXPENSE", r.getString("ref"), r.getString("party"), r.getString("head"),
              r.getString("account"), cash ? amt : 0, cash ? 0 : amt, 0);
        }));
    out.addAll(query("""
        select rt.created_at at, rt.credit_note_no ref, coalesce(nullif(u.name, ''), 'Walk-in customer') party, x.amount_paise amt, x.mode
        from pos_refund_payment x join pos_return rt on rt.id = x.return_id join pos_sale s on s.id = rt.sale_id left join users u on u.id = s.customer_id
        where x.mode <> 'ADVANCE' and rt.created_at >= :a and rt.created_at < :b""", a, b,
        r -> modeLine(r, "COUNTER_REFUND", "Refund to customer (return)")));
    out.addAll(query("""
        select r.created_at at, o.order_no ref, coalesce(nullif(u.name, ''), 'Online customer') party, r.amount_paise amt
        from refund r join payment p on p.id = r.payment_id join orders o on o.id = p.order_id left join users u on u.id = o.user_id
        where r.status <> 'FAILED' and p.provider <> 'cod' and r.created_at >= :a and r.created_at < :b""", a, b,
        r -> line(r, "ONLINE_REFUND", "Refund to online customer", "Online", false)));
    // goods of an app order taken back and paid out in cash (cash-on-delivery orders): no provider refund exists for these
    out.addAll(query("""
        select r.created_at at, o.order_no ref, coalesce(nullif(u.name, ''), 'Online customer') party, r.refund_paise amt
        from order_return r join orders o on o.id = r.order_id left join users u on u.id = o.user_id
        where r.refund_mode = 'CASH' and r.refund_paise > 0 and r.created_at >= :a and r.created_at < :b""", a, b,
        r -> line(r, "ONLINE_REFUND", "Refund to online customer (return)", "Cash", true)));
    out.addAll(manual("OUT", a, b));
  }

  /** Receipt and payment vouchers of customer and supplier accounts; a cancelled one shows again on the other side. */
  private List<Line> vouchers(String dir, Timestamp a, Timestamp b) {
    return jdbc.sql("""
        select v.at, v.voucher_no ref, coalesce(s.name, nullif(u.name, ''), 'Customer') party, v.amount_paise amt, v.mode, v.party_type, v.reversal_of is not null rev
        from party_voucher v left join users u on u.id = v.customer_id left join supplier s on s.id = v.supplier_id
        where v.direction = :d and v.at >= :a and v.at < :b""").param("d", dir).param("a", a).param("b", b)
        .query((r, i) -> {
          boolean supplier = "SUPPLIER".equals(r.getString("party_type"));
          if (r.getBoolean("rev")) return modeLine(r, "VOUCHER_CANCELLED", "IN".equals(dir) ? "Payment cancelled" : "Receipt cancelled");
          if ("IN".equals(dir)) return modeLine(r, "PARTY_RECEIVED", supplier ? "Received from supplier" : "Received from customer");
          return supplier ? modeLine(r, "SUPPLIER", "Supplier payment") : modeLine(r, "PARTY_PAID", "Paid to customer");
        }).list();
  }

  /** A bill adjusted against the customer's advance says so; the advance is not money received again. */
  private static Line withAdvance(Line l, long advance) {
    if (advance == 0) return l;
    String how = (l.how().isEmpty() ? "" : l.how() + " + ") + "Advance " + rs(advance);
    return new Line(l.at(), l.kind(), l.ref(), l.party(), l.head(), how, l.cashPaise(), l.bankPaise(), l.udharPaise());
  }

  private interface Mapper { Line map(ResultSet r) throws SQLException; }

  private List<Line> query(String sql, Timestamp a, Timestamp b, Mapper m) {
    return jdbc.sql(sql).param("a", a).param("b", b).query((r, i) -> m.map(r)).list();
  }

  /** Hand-entered movements of the money accounts (not the ones other modules post, such as expenses). */
  private List<Line> manual(String dir, Timestamp a, Timestamp b) {
    return jdbc.sql("""
        select e.at, e.note, e.amount_paise amt, e.category, ma.kind, ma.name account from money_account_entry e join money_account ma on ma.id = e.money_account_id
        where e.source_type is null and e.direction = :d and e.at >= :a and e.at < :b""").param("d", dir).param("a", a).param("b", b)
        .query((r, i) -> {
          boolean cash = "CASH".equals(r.getString("kind"));
          long amt = r.getLong("amt");
          if ("BALANCE_CORRECTION".equals(r.getString("category"))) {
            return new Line(r.getTimestamp("at").toInstant(), "BALANCE_CORRECTION", "", r.getString("note"), "Opening balance changed",
                r.getString("account"), cash ? amt : 0, cash ? 0 : amt, 0);
          }
          return new Line(r.getTimestamp("at").toInstant(), "IN".equals(dir) ? "OTHER_IN" : "OTHER_OUT", "", r.getString("note"),
              "IN".equals(dir) ? "Other money in" : "Other money out", r.getString("account"), cash ? amt : 0, cash ? 0 : amt, 0);
        }).list();
  }

  private static Line splitLine(ResultSet r, String kind, String head) throws SQLException {
    long cash = r.getLong("cash"), upi = r.getLong("upi"), card = r.getLong("card"), udhar = r.getLong("udhar");
    List<String> how = new ArrayList<>();
    if (cash > 0) how.add("Cash " + rs(cash));
    if (upi > 0) how.add("UPI " + rs(upi));
    if (card > 0) how.add("Card " + rs(card));
    if (udhar > 0) how.add("Udhar " + rs(udhar));
    return new Line(r.getTimestamp("at").toInstant(), kind, r.getString("ref"), r.getString("party"), head, String.join(" + ", how), cash, upi + card, udhar);
  }

  private static Line line(ResultSet r, String kind, String head, String how, boolean cash) throws SQLException {
    long amt = r.getLong("amt");
    return new Line(r.getTimestamp("at").toInstant(), kind, r.getString("ref"), r.getString("party"), head, how, cash ? amt : 0, cash ? 0 : amt, 0);
  }

  private static Line modeLine(ResultSet r, String kind, String head) throws SQLException {
    String mode = r.getString("mode");
    long amt = r.getLong("amt");
    boolean cash = "CASH".equals(mode);
    String how = mode.charAt(0) + mode.substring(1).toLowerCase();
    if ("UPI".equals(mode)) how = "UPI";
    String ref = r.getString("ref");
    return new Line(r.getTimestamp("at").toInstant(), kind, ref == null ? "" : ref, r.getString("party"), head, how, cash ? amt : 0, cash ? 0 : amt, 0);
  }

  private static List<Line> only(List<Line> lines, String kind) { return lines.stream().filter(l -> kind.equals(l.kind())).toList(); }

  /** Totals per name, biggest first. */
  private static List<Group> group(List<Line> lines, Function<Line, String> key) {
    Map<String, long[]> m = new LinkedHashMap<>();
    for (Line l : lines) {
      long[] v = m.computeIfAbsent(key.apply(l).isBlank() ? "-" : key.apply(l), k -> new long[3]);
      v[0]++;
      v[1] += l.cashPaise();
      v[2] += l.bankPaise();
    }
    return m.entrySet().stream().map(e -> new Group(e.getKey(), (int) e.getValue()[0], e.getValue()[1], e.getValue()[2], e.getValue()[1] + e.getValue()[2]))
        .sorted(Comparator.comparingLong(Group::totalPaise).reversed()).toList();
  }

  private static String rs(long paise) { return String.format("%d.%02d", paise / 100, Math.abs(paise % 100)); }

  // ---------------------------------------------------------------- PDF and Excel

  /** The day book as a downloadable report (PDF or Excel), laid out like the screen. */
  public ReportDoc document(DayBook d) {
    DateTimeFormatter at = DateTimeFormatter.ofPattern(d.from().equals(d.to()) ? "hh:mm a" : "dd-MM hh:mm a").withZone(SHOP);
    Totals t = d.totals();
    var b = ReportDoc.builder("Day book (rojmel)", d.shopName(), ReportExports.period(d.from(), d.to()));
    b.facts("", List.of(new ReportDoc.Fact("Opening cash", ReportDoc.money(t.openingCashPaise())),
        new ReportDoc.Fact("Opening bank", ReportDoc.money(t.openingBankPaise())),
        new ReportDoc.Fact("Cash received", ReportDoc.money(t.receivedCashPaise())),
        new ReportDoc.Fact("Bank received", ReportDoc.money(t.receivedBankPaise())),
        new ReportDoc.Fact("Cash paid", ReportDoc.money(t.paidCashPaise())),
        new ReportDoc.Fact("Bank paid", ReportDoc.money(t.paidBankPaise())),
        new ReportDoc.Fact("Closing cash", ReportDoc.money(t.closingCashPaise())),
        new ReportDoc.Fact("Closing bank", ReportDoc.money(t.closingBankPaise())),
        new ReportDoc.Fact("Sold on udhar", ReportDoc.money(t.udharGivenPaise()))));
    b.table("Money received (bill wise)", List.of(ReportDoc.text("Time"), ReportDoc.text("Bill / receipt"), ReportDoc.text("Customer / from"),
            ReportDoc.text("For"), ReportDoc.text("How paid"), ReportDoc.num("Cash"), ReportDoc.num("Bank"), ReportDoc.num("Udhar")),
        d.receipts().stream().map(l -> ReportDoc.row(at.format(l.at()), l.ref(), l.party(), l.head(), l.how(), ReportDoc.money(l.cashPaise()),
            ReportDoc.money(l.bankPaise()), l.udharPaise() == 0 ? null : ReportDoc.money(l.udharPaise()))).toList(),
        ReportDoc.row("Total received", null, null, null, null, ReportDoc.money(t.receivedCashPaise()), ReportDoc.money(t.receivedBankPaise()),
            ReportDoc.money(t.udharGivenPaise())));
    b.table("Money paid (suppliers and expenses)", List.of(ReportDoc.text("Time"), ReportDoc.text("Invoice / ref"),
            ReportDoc.text("Supplier / paid to"), ReportDoc.text("For (expense type)"), ReportDoc.text("How paid"), ReportDoc.num("Cash"),
            ReportDoc.num("Bank")),
        d.payments().stream().map(l -> ReportDoc.row(at.format(l.at()), l.ref(), l.party(), l.head(), l.how(), ReportDoc.money(l.cashPaise()),
            ReportDoc.money(l.bankPaise()))).toList(),
        ReportDoc.row("Total paid", null, null, null, null, ReportDoc.money(t.paidCashPaise()), ReportDoc.money(t.paidBankPaise())));
    for (var sec : List.of(Map.entry("Paid to suppliers (supplier wise)", d.suppliers()), Map.entry("Expenses (type wise)", d.expenses()))) {
      if (sec.getValue().isEmpty()) continue;
      long c = 0, k = 0;
      for (Group g : sec.getValue()) { c += g.cashPaise(); k += g.bankPaise(); }
      b.table(sec.getKey(), List.of(ReportDoc.text("Name"), ReportDoc.num("Payments"), ReportDoc.num("Cash"), ReportDoc.num("Bank"), ReportDoc.num("Total")),
          sec.getValue().stream().map(g -> ReportDoc.row(g.name(), g.count(), ReportDoc.money(g.cashPaise()), ReportDoc.money(g.bankPaise()),
              ReportDoc.money(g.totalPaise()))).toList(),
          ReportDoc.row("Total", null, ReportDoc.money(c), ReportDoc.money(k), ReportDoc.money(c + k)));
    }
    List<List<Object>> sum = new ArrayList<>();
    sum.add(ReportDoc.row("Opening balance (" + ReportExports.day(d.from()) + ")", ReportDoc.money(t.openingCashPaise()),
        ReportDoc.money(t.openingBankPaise()), ReportDoc.money(t.openingCashPaise() + t.openingBankPaise())));
    for (Group g : d.receiptsByKind()) {
      sum.add(ReportDoc.row("  " + g.name() + " (" + g.count() + ")", ReportDoc.money(g.cashPaise()), ReportDoc.money(g.bankPaise()), ReportDoc.money(g.totalPaise())));
    }
    sum.add(ReportDoc.row("Total received", ReportDoc.money(t.receivedCashPaise()), ReportDoc.money(t.receivedBankPaise()),
        ReportDoc.money(t.receivedCashPaise() + t.receivedBankPaise())));
    sum.add(ReportDoc.row("Total paid", ReportDoc.money(t.paidCashPaise()), ReportDoc.money(t.paidBankPaise()),
        ReportDoc.money(t.paidCashPaise() + t.paidBankPaise())));
    sum.add(ReportDoc.row("Net (received - paid)", ReportDoc.money(t.netCashPaise()), ReportDoc.money(t.netBankPaise()),
        ReportDoc.money(t.netCashPaise() + t.netBankPaise())));
    if (t.udharGivenPaise() > 0) sum.add(ReportDoc.row("Sold on udhar (not received)", null, null, ReportDoc.money(t.udharGivenPaise())));
    b.table("Total of the period", List.of(ReportDoc.text(""), ReportDoc.num("Cash"), ReportDoc.num("Bank"), ReportDoc.num("Total")), sum,
        ReportDoc.row("Closing balance (" + ReportExports.day(d.to()) + ")", ReportDoc.money(t.closingCashPaise()), ReportDoc.money(t.closingBankPaise()),
            ReportDoc.money(t.closingCashPaise() + t.closingBankPaise())));
    b.note("Cash = cash at the counter and cash on delivery. Bank = UPI, card, online, bank transfer and cheque. Udhar sold on a bill is shown but is not money received.");
    return b.build();
  }

  /** The file name without extension. */
  public static String baseName(LocalDate from, LocalDate to) { return "DAY_BOOK_" + from + (from.equals(to) ? "" : "_" + to); }

  // ---------------------------------------------------------------- Excel (old layout)

  /** The Excel file name. */
  public static String fileName(LocalDate from, LocalDate to) { return "DAY_BOOK_" + from + (from.equals(to) ? "" : "_" + to) + ".xlsx"; }

  /** The day book as one Excel sheet: money in, money out, totals by supplier and expense type, and the cash and bank totals. */
  public byte[] excel(DayBook d) {
    DateTimeFormatter at = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm").withZone(SHOP);
    DateTimeFormatter day = DateTimeFormatter.ofPattern("dd-MM-yyyy");
    XlsxSheet x = new XlsxSheet("Day book");
    x.width(0, 17).width(1, 16).width(2, 28).width(3, 28).width(4, 30).width(5, 14).width(6, 14).width(7, 14);
    int row = 0;
    x.set(row++, 0, d.shopName() + " - Day book (rojmel) " + day.format(d.from()) + (d.from().equals(d.to()) ? "" : " to " + day.format(d.to())), Style.TITLE);
    row++;
    x.set(row, 5, "Cash", Style.BOLD).set(row++, 6, "Bank", Style.BOLD);
    row = total(x, row, "Opening balance", d.totals().openingCashPaise(), d.totals().openingBankPaise(), -1);
    row++;
    x.set(row++, 0, "MONEY RECEIVED", Style.HEADER);
    row = header(x, row, "Bill / receipt", "Customer / from", "Udhar");
    for (Line l : d.receipts()) row = line(x, row, l, at, true);
    row = total(x, row, "Total received", d.totals().receivedCashPaise(), d.totals().receivedBankPaise(), d.totals().udharGivenPaise());
    row++;
    x.set(row++, 0, "MONEY PAID", Style.HEADER);
    row = header(x, row, "Invoice / ref", "Supplier / paid to", "");
    for (Line l : d.payments()) row = line(x, row, l, at, false);
    row = total(x, row, "Total paid", d.totals().paidCashPaise(), d.totals().paidBankPaise(), -1);
    row++;
    for (var sec : List.of(Map.entry("PAID TO SUPPLIERS", d.suppliers()), Map.entry("EXPENSES BY TYPE", d.expenses()))) {
      if (sec.getValue().isEmpty()) continue;
      x.set(row, 0, sec.getKey(), Style.HEADER);
      x.set(row, 5, "Cash", Style.HEADER).set(row, 6, "Bank", Style.HEADER).set(row++, 7, "Total", Style.HEADER);
      for (Group g : sec.getValue()) {
        x.set(row, 0, g.name() + " (" + g.count() + ")", Style.NORMAL);
        x.set(row, 5, g.cashPaise() / 100.0, Style.NUMBER).set(row, 6, g.bankPaise() / 100.0, Style.NUMBER).set(row++, 7, g.totalPaise() / 100.0, Style.NUMBER);
      }
      row++;
    }
    Totals t = d.totals();
    x.set(row, 0, "SUMMARY", Style.HEADER);
    x.set(row, 5, "Cash", Style.HEADER).set(row, 6, "Bank", Style.HEADER).set(row++, 7, "Total", Style.HEADER);
    row = summary(x, row, "Opening balance", t.openingCashPaise(), t.openingBankPaise());
    row = summary(x, row, "Received", t.receivedCashPaise(), t.receivedBankPaise());
    row = summary(x, row, "Paid", t.paidCashPaise(), t.paidBankPaise());
    row = summary(x, row, "Net (received - paid)", t.netCashPaise(), t.netBankPaise());
    row = summary(x, row, "Closing balance", t.closingCashPaise(), t.closingBankPaise());
    if (t.udharGivenPaise() > 0) x.set(row, 0, "Sold on udhar (not received)", Style.NORMAL).set(row++, 7, t.udharGivenPaise() / 100.0, Style.NUMBER);
    return x.toBytes();
  }

  private static int header(XlsxSheet x, int row, String ref, String party, String extra) {
    x.set(row, 0, "Date / time", Style.BOLD).set(row, 1, ref, Style.BOLD).set(row, 2, party, Style.BOLD).set(row, 3, "For", Style.BOLD)
        .set(row, 4, "How", Style.BOLD).set(row, 5, "Cash", Style.BOLD).set(row, 6, "Bank", Style.BOLD);
    if (!extra.isEmpty()) x.set(row, 7, extra, Style.BOLD);
    return row + 1;
  }

  private static int line(XlsxSheet x, int row, Line l, DateTimeFormatter at, boolean udhar) {
    x.set(row, 0, at.format(l.at()), Style.NORMAL).set(row, 1, l.ref(), Style.NORMAL).set(row, 2, l.party(), Style.NORMAL)
        .set(row, 3, l.head(), Style.NORMAL).set(row, 4, l.how(), Style.NORMAL)
        .set(row, 5, l.cashPaise() / 100.0, Style.NUMBER).set(row, 6, l.bankPaise() / 100.0, Style.NUMBER);
    if (udhar && l.udharPaise() > 0) x.set(row, 7, l.udharPaise() / 100.0, Style.NUMBER);
    return row + 1;
  }

  private static int total(XlsxSheet x, int row, String label, long cash, long bank, long udhar) {
    x.set(row, 0, label, Style.BOLD).set(row, 5, cash / 100.0, Style.BOLD_NUMBER).set(row, 6, bank / 100.0, Style.BOLD_NUMBER);
    if (udhar >= 0) x.set(row, 7, udhar / 100.0, Style.BOLD_NUMBER);
    return row + 1;
  }

  private static int summary(XlsxSheet x, int row, String label, long cash, long bank) {
    x.set(row, 0, label, Style.BOLD).set(row, 5, cash / 100.0, Style.BOLD_NUMBER).set(row, 6, bank / 100.0, Style.BOLD_NUMBER)
        .set(row, 7, (cash + bank) / 100.0, Style.BOLD_NUMBER);
    return row + 1;
  }
}
