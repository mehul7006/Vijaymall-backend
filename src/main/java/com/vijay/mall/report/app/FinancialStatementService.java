package com.vijay.mall.report.app;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.xlsx.XlsxSheet;
import com.vijay.mall.common.xlsx.XlsxSheet.Style;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.identity.infra.SmtpEmailOtpSender;
import com.vijay.mall.payment.infra.BankReportRepository;
import com.vijay.mall.pos.app.ShopService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.MailException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Profit and loss account and balance sheet, built from what the shop already records: counter bills, delivered online orders, the
 * purchase cost of every unit sold (stock lots), purchases and purchase returns, expenses, stock write-offs, card and gateway fees,
 * money accounts, customer credit and supplier dues. It is not a double-entry ledger: the owner's capital is the balancing figure.
 *
 * <p>Rules: sales and purchases are taken without GST (regular GST: tax paid on purchases is claimed back, so it is not a cost). An online
 * order counts on the day it was delivered or picked up. Expense heads whose name contains "asset" are fixed assets (kept out of the profit),
 * heads whose name contains "GST" are tax paid to the government (kept out of the profit, taken off the GST due).
 */
@Service
public class FinancialStatementService {
  private static final Logger log = LoggerFactory.getLogger(FinancialStatementService.class);
  private static final ZoneId SHOP = ZoneId.of("Asia/Kolkata");
  /** The Excel content type. */
  public static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

  /** One line of a statement. {@code kind}: ITEM, SUBTOTAL, TOTAL or NOTE. */
  public record FinLine(String label, long amountPaise, String kind) {
    static FinLine item(String l, long a) { return new FinLine(l, a, "ITEM"); }
    static FinLine sub(String l, long a) { return new FinLine(l, a, "SUBTOTAL"); }
    static FinLine total(String l, long a) { return new FinLine(l, a, "TOTAL"); }
  }

  /** A titled block of lines. */
  public record FinSection(String title, List<FinLine> lines) {}

  /** A statement: profit and loss, the cost check or the balance sheet. */
  public record FinStatement(String title, String period, List<FinSection> sections, List<String> notes) {}

  /** Both statements and the cost check for one period; the balance sheet is as on {@code to}. */
  public record FinancialReport(String shopName, LocalDate from, LocalDate to, long netProfitPaise, long netProfitByStockPaise,
                                FinStatement profitAndLoss, FinStatement costCheck, FinStatement balanceSheet) {}

  private final JdbcClient jdbc;
  private final BankReportRepository bank;
  private final ShopService shop;
  private final RuntimeSettings settings;
  private final SmtpEmailOtpSender mail;
  private final Clock clock;

  /** Creates the service. */
  public FinancialStatementService(JdbcClient jdbc, BankReportRepository bank, ShopService shop, RuntimeSettings settings, SmtpEmailOtpSender mail,
                                   Clock clock) {
    this.jdbc = jdbc;
    this.bank = bank;
    this.shop = shop;
    this.settings = settings;
    this.mail = mail;
    this.clock = clock;
  }

  /** Today in shop time. */
  public LocalDate today() { return LocalDate.now(clock.withZone(SHOP)); }

  /** 1 April of the financial year {@code d} falls in. */
  public static LocalDate yearStart(LocalDate d) { return LocalDate.of(d.getMonthValue() >= 4 ? d.getYear() : d.getYear() - 1, 4, 1); }

  private static Instant start(LocalDate d) { return d.atStartOfDay(SHOP).toInstant(); }

  private static Timestamp ts(Instant i) { return Timestamp.from(i); }

  /** The statements for {@code from}..{@code to} (both included; default this financial year up to today). */
  @Transactional(readOnly = true)
  public FinancialReport report(LocalDate from, LocalDate to) {
    LocalDate t = to == null ? today() : to;
    LocalDate f = from == null ? yearStart(t) : from;
    if (t.isBefore(f)) throw ApiException.validation("to", "must not be before the from date");
    if (ChronoUnit.DAYS.between(f, t) > 366 * 3) throw ApiException.validation("to", "at most 3 years after the from date");
    Pnl p = pnl(f, t);
    Pnl year = f.equals(yearStart(t)) ? p : pnl(yearStart(t), t);
    String period = fmt(f) + " to " + fmt(t);
    return new FinancialReport(shop.get().shopName(), f, t, p.netProfit, p.netProfitByStock, p.statement(period), p.check(period),
        balanceSheet(t, year.netProfit));
  }

  private static String fmt(LocalDate d) { return d.format(DateTimeFormatter.ofPattern("dd-MM-yyyy")); }

  // ---------------------------------------------------------------- profit and loss

  /** The figures of one period. */
  private final class Pnl {
    long storeSales, onlineSales, storeCost, onlineCost, uncosted, coins, delivery, gained, writtenOff, fees, netProfit, netProfitByStock;
    long opening, purchases, purchaseReturns, otherAdded, closing;
    List<FinLine> expenses = new ArrayList<>();
    long expenseTotal;

    FinStatement statement(String period) {
      long sales = storeSales + onlineSales;
      long cogs = storeCost + onlineCost;
      long gross = sales - cogs;
      List<FinSection> s = new ArrayList<>();
      s.add(new FinSection("Trading account", List.of(
          FinLine.item("Sales - store (counter), without GST, after returns", storeSales),
          FinLine.item("Sales - online (delivered orders), without GST, after returns", onlineSales),
          FinLine.sub("Net sales", sales),
          FinLine.item("Less: cost of goods sold (purchase cost of each item sold)", -cogs),
          FinLine.total("Gross profit" + (sales > 0 ? " (" + pct(gross, sales) + ")" : ""), gross))));
      List<FinLine> other = new ArrayList<>();
      other.add(FinLine.item("Delivery charges collected", delivery));
      if (gained > 0) other.add(FinLine.item("Stock found at stock count", gained));
      other.add(FinLine.sub("Total other income", delivery + gained));
      s.add(new FinSection("Other income", other));
      List<FinLine> exp = new ArrayList<>(expenses);
      exp.add(FinLine.item("Stock written off (expired, damaged, short at stock count)", -writtenOff));
      exp.add(FinLine.item("Card machine and payment gateway charges", -fees));
      exp.add(FinLine.item("Coins redeemed on online orders", -coins));
      exp.add(FinLine.sub("Total expenses", -(expenseTotal + writtenOff + fees + coins)));
      s.add(new FinSection("Expenses", exp));
      s.add(new FinSection("Result", List.of(FinLine.total(netProfit >= 0 ? "NET PROFIT" : "NET LOSS", netProfit))));
      List<String> notes = new ArrayList<>();
      notes.add("Sales and costs are without GST (regular GST registration).");
      notes.add("Online orders count on the day they were delivered or picked up.");
      if (uncosted > 0) notes.add(uncosted + " sold line(s) have no purchase cost (sold before stock tracking, or stock added without a cost): "
          + "their sales are included but their cost is not, so the profit is a little high.");
      notes.add("Only expenses entered in the app are counted. Expense heads with \"asset\" in the name are shown as fixed assets, "
          + "heads with \"GST\" in the name as tax paid.");
      return new FinStatement("Profit and loss account", period, s, notes);
    }

    FinStatement check(String period) {
      long cogs2 = opening + purchases - purchaseReturns + otherAdded - closing;
      long cogs1 = storeCost + onlineCost;
      long diff = cogs2 - cogs1;
      List<FinSection> s = new ArrayList<>();
      s.add(new FinSection("Cost of goods sold - stock method (opening + purchases - closing)", List.of(
          FinLine.item("Opening stock (at purchase cost)", opening),
          FinLine.item("Add: purchases, without GST", purchases),
          FinLine.item("Less: purchase returns, without GST", -purchaseReturns),
          FinLine.item("Add: stock added without a purchase (opening stock, stock count)", otherAdded),
          FinLine.item("Less: closing stock (at purchase cost)", -closing),
          FinLine.total("Cost of goods sold - stock method", cogs2))));
      s.add(new FinSection("Compared with the actual cost of items sold", List.of(
          FinLine.item("Cost of goods sold - actual (each item sold)", cogs1),
          FinLine.sub("Difference", diff),
          FinLine.item("of which: stock written off", writtenOff),
          FinLine.item("of which: stock found at stock count", -gained),
          FinLine.item("Rest (online orders packed but not delivered yet, items without a cost, timing)", diff - writtenOff + gained))));
      s.add(new FinSection("Profit by the stock method", List.of(
          FinLine.total(netProfitByStock >= 0 ? "Net profit - stock method" : "Net loss - stock method", netProfitByStock))));
      return new FinStatement("Cost check (for the CA)", period, s, List.of(
          "The stock method counts everything that left the shop: sold, damaged, expired or missing. The actual method counts only what was billed.",
          "In the stock method the write-offs are inside the cost of goods sold, so they are not taken off again."));
    }
  }

  private static String pct(long part, long whole) { return String.format(Locale.ROOT, "%.1f%%", part * 100.0 / whole); }

  private long one(String sql, Map<String, Object> params) {
    var q = jdbc.sql(sql);
    for (var e : params.entrySet()) q = q.param(e.getKey(), e.getValue());
    Number n = q.query((r, i) -> (Number) r.getObject(1)).single();
    return n == null ? 0 : Math.round(n.doubleValue());
  }

  /** Online order lines delivered or picked up in [:f, :t): when, and the order. */
  private static final String DONE = """
      done as (
        select h.order_id, min(h.created_at) as at from order_status_history h
        where h.to_status in ('DELIVERED','PICKED_UP') group by h.order_id
      )""";

  private Pnl pnl(LocalDate from, LocalDate to) {
    Instant f = start(from), t = start(to.plusDays(1));
    Map<String, Object> p = Map.of("f", ts(f), "t", ts(t));
    Pnl x = new Pnl();
    x.storeSales = one("""
        select coalesce(sum(i.taxable_paise::numeric * (i.qty - i.returned_qty) / i.qty), 0)
        from pos_sale_item i join pos_sale s on s.id = i.sale_id where s.created_at >= :f and s.created_at < :t""", p);
    x.storeCost = one("""
        select coalesce(sum(i.cost_paise - coalesce((select sum(a.returned_cost_paise) from stock_allocation a
                 where a.ref_type = 'POS_SALE_ITEM' and a.ref_id = i.id), 0)), 0)
        from pos_sale_item i join pos_sale s on s.id = i.sale_id
        where s.created_at >= :f and s.created_at < :t and i.cost_paise is not null""", p);
    long storeUncosted = one("""
        select count(*) from pos_sale_item i join pos_sale s on s.id = i.sale_id
        where s.created_at >= :f and s.created_at < :t and i.cost_paise is null""", p);
    String onlineLines = "with " + DONE + """
        select %s from order_item oi join orders o on o.id = oi.order_id join done d on d.order_id = o.id
        left join product_pos pp on pp.product_id = oi.product_id
        where d.at >= :f and d.at < :t and o.status <> 'CANCELLED'""";
    x.onlineSales = one(onlineLines.formatted("""
        coalesce(sum((oi.line_total_paise - oi.coupon_discount_paise)::numeric * (oi.qty - oi.returned_qty) / oi.qty * 100
          / (100 + coalesce(oi.gst_percent, pp.gst_percent, 0))), 0)"""), p);
    x.onlineCost = one(onlineLines.formatted("""
        coalesce(sum(oi.cost_paise - coalesce((select sum(a.returned_cost_paise) from stock_allocation a
          where a.ref_type = 'ORDER_ITEM' and a.ref_id = oi.id), 0)) filter (where oi.cost_paise is not null), 0)"""), p);
    long onlineUncosted = one(onlineLines.formatted("count(*) filter (where oi.cost_paise is null)"), p);
    x.uncosted = storeUncosted + onlineUncosted;
    String doneOrders = "with " + DONE + " select %s from orders o join done d on d.order_id = o.id where d.at >= :f and d.at < :t and o.status <> 'CANCELLED'";
    x.coins = one(doneOrders.formatted("coalesce(sum(o.coin_discount_paise), 0)"), p);
    x.delivery = one(doneOrders.formatted("coalesce(sum(o.delivery_fee_paise), 0)"), p);
    x.writtenOff = one("""
        select coalesce(sum(a.cost_paise - a.returned_cost_paise), 0) from stock_allocation a
        where a.ref_type = 'ADJUSTMENT' and a.created_at >= :f and a.created_at < :t""", p);
    x.gained = one("""
        select coalesce(round(sum(l.unit_cost * l.qty_received)), 0) from stock_lot l
        where l.source = 'ADJUSTMENT' and l.received_at >= :f and l.received_at < :t""", p);
    x.fees = one("""
        select coalesce(sum(fee_paise + tax_paise), 0) from settlement
        where coalesce(settled_at, created_at) >= :f and coalesce(settled_at, created_at) < :t""", p);
    for (var row : jdbc.sql("""
            select h.name, sum(e.amount_paise) as amt from expense e join expense_head h on h.id = e.head_id
            where e.voided_at is null and e.paid_at >= :f and e.paid_at < :t
            group by h.name order by sum(e.amount_paise) desc, h.name""").param("f", ts(f)).param("t", ts(t))
        .query((r, i) -> new Object[] {r.getString("name"), r.getLong("amt")}).list()) {
      String head = (String) row[0];
      String low = head.toLowerCase(Locale.ROOT);
      if (low.contains("asset") || low.contains("gst")) continue;
      long amt = (Long) row[1];
      x.expenses.add(FinLine.item(head, -amt));
      x.expenseTotal += amt;
    }
    long gross = x.storeSales + x.onlineSales - x.storeCost - x.onlineCost;
    long common = x.delivery - x.expenseTotal - x.fees - x.coins;
    x.netProfit = gross + common + x.gained - x.writtenOff;

    // stock method
    x.opening = stockValue(f);
    x.closing = stockValue(t);
    x.purchases = one("""
        select coalesce(sum(case when pi.taxable_paise > 0 then pi.taxable_paise else pi.qty * pi.unit_cost_paise end), 0)
        from purchase_item pi join purchase pu on pu.id = pi.purchase_id
        where pu.received_date >= cast(:fd as date) and pu.received_date <= cast(:td as date)""", Map.of("fd", from.toString(), "td", to.toString()));
    x.purchaseReturns = one("select coalesce(sum(taxable_paise), 0) from purchase_return where created_at >= :f and created_at < :t", p);
    x.otherAdded = one("""
        select coalesce(round(sum(l.unit_cost * l.qty_received)), 0) from stock_lot l
        where l.source in ('OPENING', 'ADJUSTMENT', 'TRANSFER') and l.received_at >= :f and l.received_at < :t""", p);
    long cogs2 = x.opening + x.purchases - x.purchaseReturns + x.otherAdded - x.closing;
    x.netProfitByStock = x.storeSales + x.onlineSales - cogs2 + common;
    return x;
  }

  /** Stock at purchase cost just before {@code at}: what every lot received before then still held at that moment. */
  private long stockValue(Instant at) {
    return one("""
        select coalesce(round(sum(l.unit_cost * greatest(l.qty_received - coalesce(a.used, 0), 0))), 0)
        from stock_lot l
        left join (select lot_id, sum(qty - returned_qty) as used from stock_allocation where created_at < :at group by lot_id) a on a.lot_id = l.id
        where l.received_at < :at""", Map.of("at", ts(at)));
  }

  // ---------------------------------------------------------------- balance sheet

  private FinStatement balanceSheet(LocalDate on, long yearProfit) {
    Instant t = start(on.plusDays(1));
    Map<String, Object> p = Map.of("t", ts(t));

    long fixed = 0;
    List<FinLine> fixedLines = new ArrayList<>();
    long gstPaid = 0;
    for (var row : jdbc.sql("""
            select h.name, sum(e.amount_paise) as amt from expense e join expense_head h on h.id = e.head_id
            where e.voided_at is null and e.paid_at < :t group by h.name order by h.name""").param("t", ts(t))
        .query((r, i) -> new Object[] {r.getString("name"), r.getLong("amt")}).list()) {
      String low = ((String) row[0]).toLowerCase(Locale.ROOT);
      if (low.contains("asset")) {
        fixedLines.add(FinLine.item((String) row[0] + " (at cost)", (Long) row[1]));
        fixed += (Long) row[1];
      } else if (low.contains("gst")) {
        gstPaid += (Long) row[1];
      }
    }

    long stock = stockValue(t);
    String customerBalances = "from (select sum(delta_paise) as bal from credit_ledger where created_at < :t group by user_id) b";
    long customersOwe = one("select coalesce(sum(b.bal) filter (where b.bal > 0), 0) " + customerBalances, p);
    long customerAdvance = one("select coalesce(sum(-b.bal) filter (where b.bal < 0), 0) " + customerBalances, p);
    long supplierNet = 0, supplierPay = 0, supplierAdv = 0;
    for (long due : jdbc.sql("""
            select s.id,
              coalesce((select sum(pu.total_cost_paise) from purchase pu where pu.supplier_id = s.id and pu.received_date < cast(:td as date)), 0)
              - coalesce((select sum(pp.amount_paise) from purchase_payment pp join purchase pu on pu.id = pp.purchase_id
                          where pu.supplier_id = s.id and pp.paid_at < :t and pp.mode not in ('CREDIT_NOTE', 'ADVANCE')), 0)
              - coalesce((select sum(pr.total_paise) from purchase_return pr join purchase pu on pu.id = pr.purchase_id
                          where pu.supplier_id = s.id and pr.created_at < :t), 0)
              + coalesce((select sum(sr.amount_paise) from supplier_refund sr where sr.supplier_id = s.id and sr.received_at < :t), 0)
              + coalesce((select sum(case when v.direction = 'IN' then v.amount_paise else -v.amount_paise end) from party_voucher v
                          where v.supplier_id = s.id and v.at < :t), 0)
              + coalesce((select sum(e.delta_paise) from supplier_account_entry e
                          where e.supplier_id = s.id and e.kind in ('OPENING', 'ADJUST') and e.created_at < :t), 0) as due
            from supplier s""").param("t", ts(t)).param("td", on.plusDays(1).toString()).query((r, i) -> r.getLong("due")).list()) {
      if (due > 0) supplierPay += due;
      else supplierAdv += -due;
      supplierNet += due;
    }

    List<FinLine> cash = new ArrayList<>();
    long cashTotal = 0;
    for (var acc : jdbc.sql("select id, name, kind from money_account order by kind, name")
        .query((r, i) -> new Object[] {r.getObject("id", UUID.class), r.getString("name"), r.getString("kind")}).list()) {
      long bal = bank.openingBalance((UUID) acc[0], t);
      if (bal == 0) continue;
      String kind = switch ((String) acc[2]) {
        case "CASH" -> "Cash in hand";
        case "BANK" -> "Bank";
        case "UPI" -> "UPI";
        default -> "To be received from card machine / payment gateway";
      };
      cash.add(FinLine.item(kind + " - " + acc[1], bal));
      cashTotal += bal;
    }

    long outputTax = one("""
        select coalesce(sum((i.cgst_paise + i.sgst_paise)::numeric * (i.qty - i.returned_qty) / i.qty), 0)
        from pos_sale_item i join pos_sale s on s.id = i.sale_id where s.created_at < :t""", p)
        + one("with " + DONE + """
        select coalesce(sum((oi.line_total_paise - oi.coupon_discount_paise)::numeric * (oi.qty - oi.returned_qty) / oi.qty
          * coalesce(oi.gst_percent, pp.gst_percent, 0) / (100 + coalesce(oi.gst_percent, pp.gst_percent, 0))), 0)
        from order_item oi join orders o on o.id = oi.order_id join done d on d.order_id = o.id
        left join product_pos pp on pp.product_id = oi.product_id
        where d.at < :t and o.status <> 'CANCELLED'""", p);
    long inputTax = one("""
        select coalesce(sum(pi.cgst_paise + pi.sgst_paise + pi.igst_paise + pi.cess_paise), 0)
        from purchase_item pi join purchase pu on pu.id = pi.purchase_id where pu.received_date < cast(:td as date)""",
        Map.of("td", on.plusDays(1).toString()))
        - one("select coalesce(sum(cgst_paise + sgst_paise + igst_paise + cess_paise), 0) from purchase_return where created_at < :t", p);
    long gstNet = outputTax - inputTax - gstPaid;

    long advance = one("with " + DONE + """
        , cancelled as (select order_id, min(created_at) as at from order_status_history where to_status = 'CANCELLED' group by order_id)
        select coalesce(sum(pay.amount_paise), 0) from payment pay
        left join done d on d.order_id = pay.order_id left join cancelled c on c.order_id = pay.order_id
        where pay.captured_at is not null and pay.captured_at < :t
          and (d.at is null or d.at >= :t) and (c.at is null or c.at >= :t)""", p);

    List<FinSection> s = new ArrayList<>();
    List<FinLine> assets = new ArrayList<>();
    assets.addAll(fixedLines);
    if (fixed > 0) assets.add(FinLine.sub("Fixed assets", fixed));
    assets.add(FinLine.item("Closing stock (at purchase cost)", stock));
    assets.add(FinLine.item("Sundry debtors: customers owe the shop (udhar / credit sales)", customersOwe));
    if (supplierAdv > 0) assets.add(FinLine.item("Advance / credit with suppliers", supplierAdv));
    if (gstNet < 0) assets.add(FinLine.item("GST input credit to carry forward", -gstNet));
    assets.addAll(cash);
    long totalAssets = fixed + stock + customersOwe + supplierAdv + (gstNet < 0 ? -gstNet : 0) + cashTotal;
    assets.add(FinLine.total("TOTAL ASSETS", totalAssets));
    s.add(new FinSection("Assets (what the shop has)", assets));

    List<FinLine> liab = new ArrayList<>();
    liab.add(FinLine.item("Sundry creditors: suppliers to be paid", supplierPay));
    if (gstNet > 0) liab.add(FinLine.item("GST collected, still to be paid to the government", gstNet));
    if (advance > 0) liab.add(FinLine.item("Paid online, not delivered yet (advance from customers)", advance));
    if (customerAdvance > 0) liab.add(FinLine.item("Advance received from customers", customerAdvance));
    long totalLiab = supplierPay + Math.max(gstNet, 0) + advance + customerAdvance;
    liab.add(FinLine.sub("Total liabilities", totalLiab));
    s.add(new FinSection("Liabilities (what the shop owes)", liab));

    long capital = totalAssets - totalLiab - yearProfit;
    s.add(new FinSection("Owner's capital", List.of(
        FinLine.item("Capital (balancing figure: owner's money put in, past profits, less drawings)", capital),
        FinLine.item("Add: profit of this financial year (" + fmt(yearStart(on)) + " to " + fmt(on) + ")", yearProfit),
        FinLine.sub("Total owner's capital", capital + yearProfit),
        FinLine.total("TOTAL LIABILITIES AND CAPITAL", totalLiab + capital + yearProfit))));
    return new FinStatement("Balance sheet", "as on " + fmt(on), s, List.of(
        "The app is not a full double-entry book, so the owner's capital is worked out as the balancing figure.",
        "Fixed assets are expenses entered under a head with \"asset\" in the name, at cost, without depreciation.",
        "GST: tax collected on sales, less GST paid on purchases, less payments entered under a \"GST\" expense head.",
        "Money accounts include opening balances only if they were entered in the account book.",
        "Customer coins not used yet are not shown as a liability."));
  }

  // ---------------------------------------------------------------- Excel and e-mail

  /** The file name of the Excel download. */
  public static String fileName(LocalDate from, LocalDate to) { return "PROFIT_LOSS_BALANCE_SHEET_" + from + "_" + to + ".xlsx"; }

  /** The three statements on one sheet. */
  public byte[] excel(FinancialReport r) {
    XlsxSheet x = new XlsxSheet("Financial statements");
    x.width(0, 70).width(1, 18);
    int row = 0;
    x.set(row++, 0, r.shopName(), Style.TITLE);
    for (FinStatement st : List.of(r.profitAndLoss(), r.balanceSheet(), r.costCheck())) {
      row++;
      x.set(row, 0, st.title().toUpperCase(Locale.ROOT) + " - " + st.period(), Style.HEADER);
      x.set(row++, 1, "Rs", Style.HEADER);
      for (FinSection sec : st.sections()) {
        x.set(row++, 0, sec.title(), Style.BOLD);
        for (FinLine l : sec.lines()) {
          boolean strong = !"ITEM".equals(l.kind());
          x.set(row, 0, ("ITEM".equals(l.kind()) ? "    " : "") + l.label(), strong ? Style.BOLD : Style.NORMAL);
          x.set(row++, 1, l.amountPaise() / 100.0, strong ? Style.BOLD_NUMBER : Style.NUMBER);
        }
      }
      for (String n : st.notes()) x.set(row++, 0, "Note: " + n, Style.NORMAL);
    }
    return x.toBytes();
  }

  /** E-mails the Excel file to the CA (the same address as the GST computation). */
  public String send(LocalDate from, LocalDate to) {
    String addr = settings.get(Settings.GST_REPORT_CA_EMAIL).strip();
    if (addr.isEmpty() || !addr.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "CA_EMAIL_MISSING", "Type the CA's e-mail address first (GST computation screen)",
          Map.of("field", "gstReport.caEmail"));
    }
    FinancialReport r = report(from, to);
    try {
      mail.sendFile(addr, r.shopName() + " - Profit and loss and balance sheet " + fmt(r.from()) + " to " + fmt(r.to()),
          "Dear Sir/Madam,\n\nPlease find attached the profit and loss account and balance sheet of " + r.shopName() + " for "
              + fmt(r.from()) + " to " + fmt(r.to()) + ".\n\nNet profit: Rs " + String.format(Locale.ROOT, "%,.2f", r.netProfitPaise() / 100.0)
              + "\n\nRegards,\n" + r.shopName(),
          fileName(r.from(), r.to()), excel(r), XLSX);
    } catch (MailException e) {
      log.error("Could not e-mail the financial statements ({}): {}", e.getClass().getSimpleName(), e.getMessage());
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "FINANCIALS_MAIL_FAILED",
          "The e-mail could not be sent. Check the e-mail (SMTP) settings and try again.");
    }
    return addr;
  }
}
