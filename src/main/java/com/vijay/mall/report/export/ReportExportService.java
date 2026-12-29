package com.vijay.mall.report.export;

import static com.vijay.mall.common.export.ReportDoc.money;
import static com.vijay.mall.common.export.ReportDoc.num;
import static com.vijay.mall.common.export.ReportDoc.row;
import static com.vijay.mall.common.export.ReportDoc.text;

import com.vijay.mall.catalog.app.CatalogService;
import com.vijay.mall.common.StockQuantity;
import com.vijay.mall.common.Page;
import com.vijay.mall.common.ReferenceNumbers;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.export.ReportDoc;
import com.vijay.mall.common.export.ReportDoc.Col;
import com.vijay.mall.common.export.ReportDoc.Fact;
import com.vijay.mall.common.export.ReportExports;
import com.vijay.mall.expense.app.ExpenseService;
import com.vijay.mall.expense.infra.ExpenseRepository;
import com.vijay.mall.inventory.app.LotReportService;
import com.vijay.mall.inventory.domain.RemovalReason;
import com.vijay.mall.inventory.infra.LotReportRepository;
import com.vijay.mall.payment.app.BankReportService;
import com.vijay.mall.payment.infra.BankReportRepository;
import com.vijay.mall.payroll.app.PayrollService;
import com.vijay.mall.pos.app.ShiftService;
import com.vijay.mall.pos.app.ShopService;
import com.vijay.mall.pos.domain.InvoiceNumbers;
import com.vijay.mall.purchasing.app.PurchaseReportService;
import com.vijay.mall.purchasing.infra.PurchaseReportRepository;
import com.vijay.mall.report.app.AuditLogService;
import com.vijay.mall.report.app.CounterControlsService;
import com.vijay.mall.report.app.CreditReportService;
import com.vijay.mall.report.app.DestroyedStockService;
import com.vijay.mall.report.app.ExpiryReportService;
import com.vijay.mall.report.app.FinancialStatementService;
import com.vijay.mall.report.app.GstComputationService;
import com.vijay.mall.report.app.ReportService;
import com.vijay.mall.report.app.ReportSummaryService;
import com.vijay.mall.report.app.SalesRegisterService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.IntFunction;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every admin report as a downloadable document (PDF or Excel through {@link ReportExports}): the same figures as the screen, with all the
 * rows (at most {@link #CAP}; a note says when more were left out).
 */
@Service
@Transactional(readOnly = true)
public class ReportExportService {
  /** Most rows put in one file. */
  public static final int CAP = 20_000;
  private static final ZoneId IST = InvoiceNumbers.SHOP_ZONE;
  private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("dd-MM-yyyy hh:mm a", Locale.ENGLISH);
  static final String CUT = "Only the first " + String.format("%,d", CAP) + " rows are in this file. Pick a shorter period for the rest.";

  private final ShopService shop;
  private final JdbcClient jdbc;
  private final Clock clock;
  private final ReferenceNumbers references;
  private final GstComputationService gst;
  private final FinancialStatementService fin;
  private final SalesRegisterService sales;
  private final ReportSummaryService summaries;
  private final CreditReportService credit;
  private final CounterControlsService controls;
  private final ExpiryReportService expiry;
  private final DestroyedStockService destroyed;
  private final CatalogService catalog;
  private final ReportService reports;
  private final LotReportService lots;
  private final PurchaseReportService purchases;
  private final ExpenseService expenses;
  private final BankReportService bank;
  private final PayrollService payroll;
  private final ShiftService shifts;
  private final AuditLogService audit;

  /** Creates the service. */
  public ReportExportService(ShopService shop, JdbcClient jdbc, Clock clock, ReferenceNumbers references, GstComputationService gst,
                             FinancialStatementService fin, SalesRegisterService sales, ReportSummaryService summaries, CreditReportService credit,
                             CounterControlsService controls, ExpiryReportService expiry, ReportService reports, LotReportService lots,
                             PurchaseReportService purchases, ExpenseService expenses, BankReportService bank, PayrollService payroll,
                             ShiftService shifts, AuditLogService audit, DestroyedStockService destroyed, CatalogService catalog) {
    this.destroyed = destroyed;
    this.catalog = catalog;
    this.shop = shop;
    this.jdbc = jdbc;
    this.clock = clock;
    this.references = references;
    this.gst = gst;
    this.fin = fin;
    this.sales = sales;
    this.summaries = summaries;
    this.credit = credit;
    this.controls = controls;
    this.expiry = expiry;
    this.reports = reports;
    this.lots = lots;
    this.purchases = purchases;
    this.expenses = expenses;
    this.bank = bank;
    this.payroll = payroll;
    this.shifts = shifts;
    this.audit = audit;
  }

  /** A document and the file name (without extension) it downloads as. */
  public record Export(ReportDoc doc, String baseName) {}

  // ================================================================== GST and accounts

  /** The month's GST computation (inward, outward, credited). */
  public Export gst(String month) {
    YearMonth m = gst.month(month);
    var c = gst.compute(m);
    var b = ReportDoc.builder("GST computation", c.shopName(), m + " (" + ReportExports.period(c.from(), c.to()) + ")");
    List<Col> cols = List.of(num("GST %"), num("Taxable"), num("SGST"), num("CGST"), num("IGST"), num("Cess"), num("Net amount"));
    for (var side : List.of(Map.entry("Inward (purchases)", c.inward()), Map.entry("Outward (sales)", c.outward()))) {
      List<List<Object>> rows = new ArrayList<>();
      for (var r : side.getValue().rows()) rows.add(gstRow(pct(r.gstPercent()), r, r.netPaise()));
      b.table(side.getKey(), cols, rows, gstRow("TOTAL", side.getValue().total(), side.getValue().total().netPaise()));
    }
    List<List<Object>> sum = new ArrayList<>();
    sum.add(gstRow("Inward tax", c.inward().total(), c.inward().total().netPaise()));
    sum.add(gstRow("Outward tax", c.outward().total(), c.outward().total().netPaise()));
    b.table("Summary", List.of(text(""), num("Taxable"), num("SGST"), num("CGST"), num("IGST"), num("Cess"), num("Net / tax")), sum,
        gstRow("Credited tax (outward - inward)", c.credited(), c.credited().taxPaise()));
    return new Export(b.build(), "GST_COMPUTATION_" + m);
  }

  private static List<Object> gstRow(Object first, GstComputationService.Row r, long last) {
    return row(first, money(r.taxablePaise()), money(r.sgstPaise()), money(r.cgstPaise()), money(r.igstPaise()), money(r.cessPaise()), money(last));
  }

  /** Profit and loss, the cost check and the balance sheet. */
  public Export financials(LocalDate from, LocalDate to) {
    var r = fin.report(from, to);
    var b = ReportDoc.builder("Profit and loss and balance sheet", r.shopName(), ReportExports.period(r.from(), r.to()));
    b.facts("", List.of(new Fact("Net profit", money(r.netProfitPaise())), new Fact("Net profit (by stock)", money(r.netProfitByStockPaise()))));
    for (var st : List.of(r.profitAndLoss(), r.costCheck(), r.balanceSheet())) {
      List<List<Object>> rows = new ArrayList<>();
      for (var sec : st.sections()) {
        rows.add(row(sec.title().toUpperCase(Locale.ROOT), null));
        for (var l : sec.lines()) rows.add(row(("ITEM".equals(l.kind()) ? "    " : "") + l.label(), money(l.amountPaise())));
      }
      b.table(st.title() + " - " + st.period(), List.of(text("Particulars"), num("Amount")), rows, null);
      for (String n : st.notes()) b.note(n);
    }
    return new Export(b.build(), "PROFIT_LOSS_BALANCE_SHEET_" + r.from() + "_" + r.to());
  }

  // ================================================================== sales

  /** The sales register: every bill of the range with the totals and the money by mode. */
  public Export salesRegister(LocalDate from, LocalDate to, String source) {
    var r = sales.registerAll(from, to, source);
    var t = r.totals();
    var b = ReportDoc.builder("Sales register", shopName(), ReportExports.period(r.from(), r.to()) + sourceLabel(r.source()));
    List<Fact> facts = new ArrayList<>(List.of(new Fact("Bills", t.bills()), new Fact("Bill total", money(t.billPaise())),
        new Fact("Returned", money(t.returnedPaise())), new Fact("Discount", money(t.discountPaise())), new Fact("GST", money(t.gstPaise())),
        new Fact("Sale (without GST)", money(t.salePaise())), new Fact("Cost", money(t.costPaise())), new Fact("Profit", money(t.profitPaise())),
        new Fact("Profit %", percent(t.profitPercent()))));
    if (t.billsCostUnknown() > 0) facts.add(new Fact("Bills with unknown cost", t.billsCostUnknown()));
    b.facts("Totals", facts);
    List<Fact> modes = new ArrayList<>();
    for (var p : t.byMode()) modes.add(new Fact(p.mode(), money(p.amountPaise())));
    b.facts("Received by mode", modes);
    List<List<Object>> rows = new ArrayList<>();
    for (var x : cap(r.bills())) {
      rows.add(row(when(x.at()), x.billNo(), x.source(), x.customer(), x.status(), x.items(), money(x.billPaise()), money(x.returnedPaise()),
          money(x.discountPaise()), money(x.gstPaise()), money(x.salePaise()), money(x.costPaise()), money(x.profitPaise()), percent(x.profitPercent()),
          pays(x.payments())));
    }
    b.table("Bills", List.of(text("Date"), text("Bill no"), text("From"), text("Customer"), text("Status"), num("Items"), num("Bill"),
            num("Returned"), num("Discount"), num("GST"), num("Sale"), num("Cost"), num("Profit"), num("Profit %"), text("Payment")), rows,
        row("TOTAL", "", "", "", "", t.items(), money(t.billPaise()), money(t.returnedPaise()), money(t.discountPaise()), money(t.gstPaise()),
            money(t.salePaise()), money(t.costPaise()), money(t.profitPaise()), percent(t.profitPercent()), ""));
    if (r.bills().size() > CAP) b.note(CUT);
    if (t.billsCostUnknown() > 0) b.note("Profit leaves out the bills whose purchase cost is not known.");
    return new Export(b.build(), "SALES_REGISTER_" + r.from() + "_" + r.to());
  }

  /** Item-wise sales of the range, grouped by category. */
  public Export itemSales(LocalDate from, LocalDate to, String source) {
    var r = sales.items(from, to, source);
    var b = ReportDoc.builder("Item-wise sales", shopName(), ReportExports.period(r.from(), r.to()) + sourceLabel(r.source()));
    b.facts("Totals", List.of(new Fact("Products", r.items().size()), new Fact("Value", money(r.valuePaise())), new Fact("Sale (without GST)",
        money(r.salePaise())), new Fact("Cost", money(r.costPaise())), new Fact("Profit", money(r.profitPaise())), new Fact("Profit %",
        percent(r.profitPercent()))));
    List<List<Object>> rows = new ArrayList<>();
    long qtyBills = 0;
    for (var x : cap(r.items())) {
      qtyBills += x.bills();
      rows.add(row(x.category(), x.name(), qty(x.qty(), x.weighed()), x.bills(), money(x.discountPaise()), money(x.valuePaise()),
          money(x.gstPaise()), money(x.salePaise()), x.costComplete() ? money(x.costPaise()) : "?", money(x.profitPaise()), percent(x.profitPercent())));
    }
    b.table("Products", List.of(text("Category"), text("Product"), num("Qty"), num("Bills"), num("Discount"), num("Value"), num("GST"), num("Sale"),
        num("Cost"), num("Profit"), num("Profit %")), rows, row("TOTAL", "", "", "", "", money(r.valuePaise()), "", money(r.salePaise()),
        money(r.costPaise()), money(r.profitPaise()), percent(r.profitPercent())));
    if (r.items().size() > CAP) b.note(CUT);
    if (r.productsCostUnknown() > 0) b.note(r.productsCostUnknown() + " product(s) have no known purchase cost; they are left out of the profit.");
    return new Export(b.build(), "ITEM_SALES_" + r.from() + "_" + r.to());
  }

  /** The sales summary: totals, day by day and the top products. */
  public Export summary(String period, LocalDate from, LocalDate to) {
    var s = summaries.summary(period, from, to);
    var b = ReportDoc.builder("Sales summary", shopName(), ReportExports.period(s.from(), s.to()));
    b.facts("Totals", List.of(new Fact("Sales", money(s.salesPaise())), new Fact("Bills + orders", s.orders()),
        new Fact("Counter sales", money(s.posSalesPaise())), new Fact("Counter bills", s.posBills()), new Fact("Online sales", money(s.onlineSalesPaise())),
        new Fact("Online orders", s.onlineOrders()), new Fact("Counter refunds", money(s.posRefundsPaise())),
        new Fact("Online refunds", money(s.onlineRefundsPaise())), new Fact("Udhar given", money(s.creditGivenPaise())),
        new Fact("Udhar recovered", money(s.creditRecoveredPaise())), new Fact("Udhar outstanding now", money(s.outstandingCreditPaise())),
        new Fact("Coins issued", s.coinsIssued())));
    List<List<Object>> days = new ArrayList<>();
    for (var d : s.byDay()) days.add(row(ReportExports.day(d.date()), d.orders(), money(d.salesPaise())));
    b.table("Day by day", List.of(text("Date"), num("Bills + orders"), num("Sales")), days, row("TOTAL", s.orders(), money(s.salesPaise())));
    List<List<Object>> top = new ArrayList<>();
    int i = 1;
    Map<UUID, String> weighed = catalog.weighedUnits(s.topProducts().stream().map(p -> p.productId()).toList());
    for (var p : s.topProducts()) top.add(row(i++, p.name(), StockQuantity.cell(p.qty(), weighed.get(p.productId())), money(p.salesPaise())));
    b.table("Top products", List.of(num("#"), text("Product"), num("Qty"), num("Sales")), top, null);
    b.note("Refunds are listed apart and are not taken off the sales.");
    return new Export(b.build(), "SALES_SUMMARY_" + s.from() + "_" + s.to());
  }

  /** Margin by product, category or day: revenue before tax against lot cost. */
  public Export margin(String groupBy, LocalDate from, LocalDate to) {
    String g = groupBy == null || groupBy.isBlank() ? "product" : groupBy.strip().toLowerCase(Locale.ROOT);
    LocalDate today = today();
    LocalDate f = from != null ? from : (to != null ? to : today).withDayOfMonth(1);
    LocalDate t = to != null ? to : today;
    var all = all(p -> lots.margin(g, from, to, p, 50));
    var b = ReportDoc.builder("Margin by " + g, shopName(), ReportExports.period(f, t));
    List<List<Object>> rows = new ArrayList<>();
    long rev = 0, cost = 0, mar = 0, unc = 0;
    for (var r : all.items()) {
      rev += r.revenuePaise();
      cost += r.costPaise();
      mar += r.marginPaise();
      unc += r.uncostedLines();
      rows.add(row(r.name() == null || r.name().isBlank() ? r.key() : r.name(), money(r.revenuePaise()), money(r.costPaise()), money(r.marginPaise()),
          percent(r.marginPercent()), r.uncostedLines()));
    }
    b.table("", List.of(text("day".equals(g) ? "Day" : "category".equals(g) ? "Category" : "Product"), num("Revenue (without GST)"), num("Cost"),
        num("Margin"), num("Margin %"), num("Lines without cost")), rows, row("TOTAL", money(rev), money(cost), money(mar),
        percent(rev == 0 ? null : Math.round(mar * 1000.0 / rev) / 10.0), unc));
    if (all.truncated()) b.note(CUT);
    return new Export(b.build(), "MARGIN_" + g.toUpperCase(Locale.ROOT) + "_" + f + "_" + t);
  }

  /** Discounts, refunds and drawer differences by cashier. */
  public Export counterControls(String period, LocalDate from, LocalDate to) {
    var r = controls.report(period, from, to);
    var b = ReportDoc.builder("Counter controls", shopName(), ReportExports.period(r.from(), r.to()));
    List<List<Object>> rows = new ArrayList<>();
    for (var c : r.cashiers()) {
      rows.add(row(c.name(), c.bills(), money(c.salesPaise()), c.manualDiscounts(), money(c.manualDiscountPaise()), percent(c.discountPercentOfSales()),
          c.returns(), money(c.refundsPaise()), percent(c.refundPercentOfSales()), c.shiftsClosed(), money(c.shiftVariancePaise())));
    }
    b.table("By cashier", List.of(text("Cashier"), num("Bills"), num("Sales"), num("Manual discounts"), num("Discount amount"), num("Discount %"),
        num("Returns"), num("Refunds"), num("Refund %"), num("Shifts closed"), num("Drawer short (-) / over")), rows, null);
    return new Export(b.build(), "COUNTER_CONTROLS_" + r.from() + "_" + r.to());
  }

  // ================================================================== udhar

  /** The udhar (credit) report of a period. */
  public Export creditReport(String period, LocalDate from, LocalDate to) {
    var r = credit.report(period, from, to);
    var b = ReportDoc.builder("Udhar (credit) report", shopName(), ReportExports.period(r.from(), r.to()));
    b.facts("Totals", List.of(new Fact("Outstanding now", money(r.outstandingPaise())), new Fact("Customers with dues", r.customersWithDues()),
        new Fact("Udhar given", money(r.givenPaise())), new Fact("Cancelled by returns", money(r.returnedPaise())),
        new Fact("Recovered", money(r.recoveredPaise())), new Fact("Written off", money(r.writtenOffPaise())), new Fact("Added", money(r.addedPaise()))));
    List<Fact> modes = new ArrayList<>();
    r.recoveredByMode().forEach((k, v) -> modes.add(new Fact("Recovered " + k, money(v))));
    b.facts("Recovered by mode", modes);
    List<List<Object>> types = new ArrayList<>();
    for (var t : r.salesByPaymentType()) types.add(row(t.type(), t.bills(), money(t.totalPaise())));
    b.table("Counter bills by payment type", List.of(text("Payment type"), num("Bills"), num("Total")), types, null);
    List<List<Object>> days = new ArrayList<>();
    long g = 0, rc = 0;
    for (var d : r.byDay()) {
      g += d.creditGivenPaise();
      rc += d.recoveredPaise();
      days.add(row(ReportExports.day(d.date()), money(d.creditGivenPaise()), money(d.recoveredPaise())));
    }
    b.table("Day by day", List.of(text("Date"), num("Given"), num("Recovered")), days, row("TOTAL", money(g), money(rc)));
    b.table("Top debtors", debtorCols(), debtorRows(r.topDebtors()), null);
    return new Export(b.build(), "UDHAR_REPORT_" + r.from() + "_" + r.to());
  }

  /** Udhar accounts (sundry debtors), with the same filters as the screen. */
  public Export creditAccounts(boolean outstandingOnly, boolean eligibleOnly, String q) {
    var all = all(p -> credit.debtors(outstandingOnly, eligibleOnly, q, p, 50));
    var b = ReportDoc.builder("Udhar accounts (sundry debtors)", shopName(), "As on " + ReportExports.day(today()));
    long bal = all.items().stream().mapToLong(CreditReportService.Debtor::balancePaise).sum();
    b.facts("", List.of(new Fact("Customers", all.items().size()), new Fact("Total balance", money(bal))));
    b.table("", debtorCols(), debtorRows(all.items()), row("TOTAL", "", money(bal), "", "", "", "", ""));
    if (all.truncated()) b.note(CUT);
    if (q != null && !q.isBlank()) b.note("Search: " + q.strip());
    return new Export(b.build(), "UDHAR_ACCOUNTS_" + today());
  }

  private static List<Col> debtorCols() {
    return List.of(text("Customer"), text("Mobile"), num("Balance"), num("Limit"), num("Available"), text("Blocked"), text("Last bill"),
        text("Last payment"));
  }

  private static List<List<Object>> debtorRows(List<CreditReportService.Debtor> ds) {
    List<List<Object>> rows = new ArrayList<>();
    for (var d : ds) {
      rows.add(row(d.name(), d.mobile(), money(d.balancePaise()), money(d.limitPaise()), money(d.availablePaise()), d.blocked() ? "Yes" : "",
          when(d.lastSaleAt()), when(d.lastPaymentAt())));
    }
    return rows;
  }

  // ================================================================== stock

  private static final String PER_KG = "The cost of loose items is for 1 kg (or 1 litre).";

  /** Lots expiring in a date range, day by day. */
  public Export expiry(LocalDate from, LocalDate to) {
    var r = expiry.report(from, to);
    var b = ReportDoc.builder("Expiry report", shopName(), ReportExports.period(r.from(), r.to()));
    long pieces = 0, grams = 0;
    for (var d : r.days()) {
      for (var l : d.items()) {
        if (l.weighedUnit() == null) pieces += l.qty();
        else grams += l.qty();
      }
    }
    Object qty = StockQuantity.total(pieces, grams);
    b.facts("", List.of(new Fact("Lots", r.lots()), new Fact("Qty", qty), new Fact("Value at cost", money(r.valuePaise()))));
    List<List<Object>> rows = new ArrayList<>();
    for (var d : r.days()) {
      for (var l : d.items()) {
        rows.add(row(ReportExports.day(d.date()), d.daysLeft() < 0 ? "Expired" : d.daysLeft() + " days", l.name(), l.packSize(), l.batchNo(),
            StockQuantity.cell(l.qty(), l.weighedUnit()), money(l.weighedUnit() == null ? l.unitCostPaise() : Math.round(l.valuePaise() * 1000.0 / l.qty())),
            money(l.valuePaise()), money(l.mrpPaise()), ReportExports.day(l.purchaseDate()), l.supplierName(), l.invoiceNo()));
      }
    }
    b.table("Lots", List.of(text("Expiry"), text("Left"), text("Product"), text("Pack"), text("Batch"), num("Qty"), num("Cost"), num("Value"),
        num("MRP"), text("Bought"), text("Supplier"), text("Invoice")), rows, row("TOTAL", "", "", "", "", qty, "", money(r.valuePaise()), "", "",
        "", ""));
    if (r.truncated()) b.note("Only part of the lots fit; pick a shorter period for the rest.");
    b.note(PER_KG);
    return new Export(b.build(), "EXPIRY_" + r.from() + "_" + r.to());
  }

  /** Stock removed without a sale, newest first, with the cost per reason. */
  public Export destroyed(LocalDate from, LocalDate to, String reason) {
    var r = destroyed.report(from, to, reason);
    var b = ReportDoc.builder("Destroyed stock", shopName(), ReportExports.period(r.from(), r.to()));
    List<Fact> facts = new ArrayList<>(List.of(new Fact("Entries", r.entries()), new Fact("Loss at cost", money(r.costPaise()))));
    for (var s : r.reasons()) facts.add(new Fact(RemovalReason.parse(s.reason()).label(), money(s.costPaise())));
    b.facts("", facts);
    List<List<Object>> rows = new ArrayList<>();
    for (var x : r.items()) {
      rows.add(row(when(x.at()), x.name(), x.packSize(), x.batchNo(), ReportExports.day(x.expiryDate()), StockQuantity.cell(x.qty(), x.weighedUnit()), x.costKnown() ? money(x.costPaise() - x.returnedCostPaise()) : "?",
          x.returnedQty() == 0 ? "" : StockQuantity.text(x.returnedQty(), x.weighedUnit()) + " (" + x.supplierNote() + ")", RemovalReason.parse(x.reason()).label(), x.comment(), x.by().isEmpty() ? "Automatic" : x.by()));
    }
    b.table("", List.of(text("Date"), text("Product"), text("Pack"), text("Batch"), text("Expiry"), num("Qty"), num("Loss"), text("Sent to supplier"), text("Reason"),
        text("Comment"), text("By")), rows, row("TOTAL", "", "", "", "", "", money(r.costPaise()), "", "", "", ""));
    b.note("Removed without a sale: not in sales, GST on sales, cash or bank. The cost is the \"Stock written off\" loss. "
        + "Units sent to the supplier with a debit note are not a loss.");
    if (r.truncated()) b.note("Only the newest " + DestroyedStockService.MAX_ROWS + " entries fit; pick a shorter period for the rest.");
    return new Export(b.build(), "DESTROYED_STOCK_" + r.from() + "_" + r.to());
  }

  /** Lots with stock expiring within {@code days} days (expired ones included). */
  public Export expiring(Integer days) {
    var r = lots.expiring(days);
    var b = ReportDoc.builder("Expiring stock", shopName(), "Up to " + ReportExports.day(r.until()) + " (" + r.days() + " days)");
    List<List<Object>> rows = new ArrayList<>();
    Map<UUID, String> weighed = catalog.weighedUnits(r.lots().stream().map(l -> l.productId()).distinct().toList());
    long value = 0, qty = 0, grams = 0;
    for (var l : r.lots()) {
      String unit = weighed.get(l.productId());
      long v = l.unitCost() == null ? 0 : l.unitCost().multiply(BigDecimal.valueOf(l.qtyRemaining())).setScale(0, RoundingMode.HALF_UP).longValue();
      value += v;
      if (unit == null) qty += l.qtyRemaining();
      else grams += l.qtyRemaining();
      rows.add(row(ReportExports.day(l.expiryDate()), l.productName(), l.batchNo(), StockQuantity.cell(l.qtyRemaining(), unit), l.costKnown() ? money(v) : "?",
          money(l.mrpPaise()), l.supplierName(), l.invoiceNo()));
    }
    b.table("", List.of(text("Expiry"), text("Product"), text("Batch"), num("Qty left"), num("Value at cost"), num("MRP"), text("Supplier"),
        text("Invoice")), rows, row("TOTAL", "", "", StockQuantity.total(qty, grams), money(value), "", "", ""));
    if (r.truncated()) b.note("Only the first " + LotReportService.MAX_ROWS + " lots are listed.");
    return new Export(b.build(), "EXPIRING_STOCK_" + today());
  }

  /** Stock value at cost by product or category. */
  public Export valuation(String groupBy) {
    String g = "category".equalsIgnoreCase(groupBy == null ? "" : groupBy.strip()) ? "category" : "product";
    var first = lots.valuation(g, 0, 50);
    var all = all(p -> p == 0 ? first.rows() : lots.valuation(g, p, 50).rows());
    var t = first.total();
    var b = ReportDoc.builder("Stock valuation by " + g, shopName(), "As on " + ReportExports.day(today()));
    b.facts("", List.of(new Fact("Units", t.qtyText()), new Fact("Value at cost", money(t.valuePaise())),
        new Fact("Products without cost", t.costUnknownProducts()), new Fact("Units without cost", t.costUnknownText())));
    List<List<Object>> rows = new ArrayList<>();
    for (var r : all.items()) rows.add(row(r.name(), r.qtyText(), money(r.valuePaise()), r.costUnknownText()));
    b.table("", List.of(text("category".equals(g) ? "Category" : "Product"), num("Units"), num("Value at cost"), num("Units without cost")), rows,
        row("TOTAL", t.qtyText(), money(t.valuePaise()), t.costUnknownText()));
    if (all.truncated()) b.note(CUT);
    return new Export(b.build(), "STOCK_VALUATION_" + today());
  }

  /** Products at or below their stock alert level. */
  public Export lowStock(int limit) {
    var items = reports.lowStock(limit);
    var b = ReportDoc.builder("Low stock", shopName(), "As on " + ReportExports.day(today()));
    List<List<Object>> rows = new ArrayList<>();
    int i = 1;
    for (var x : items) rows.add(row(i++, x.name(), x.qtyText()));
    b.table("", List.of(num("#"), text("Product"), num("Stock")), rows, null);
    return new Export(b.build(), "LOW_STOCK_" + today());
  }

  /** One stock movement as read for the download. */
  private record Move(Instant at, UUID productId, String name, String pack, String weighedUnit, int delta, String reason, UUID refId, UUID actorId) {}

  /**
   * Stock movements of a period (both days included, India time; default the last 30 days): an item-wise summary (purchased in, returned to
   * supplier, sold out, destroyed, other, net) and the movement list. {@code productId} limits it to one product.
   */
  public Export stockMovements(UUID productId, LocalDate from, LocalDate to) {
    LocalDate t = to != null ? to : today();
    LocalDate f = from != null ? from : t.minusDays(29);
    if (f.isAfter(t)) throw ApiException.validation("from", "must not be after to");
    if (ChronoUnit.DAYS.between(f, t) > 366) throw ApiException.validation("to", "at most 366 days at a time");
    List<Move> moves = jdbc.sql("select m.created_at, m.product_id, p.name_en, p.pack_size, p.unit, m.delta, m.reason, m.ref_id, m.actor_id, "
            + "case when x.sold_by = 'WEIGHT' then p.unit end "
            + "from stock_movement m join product p on p.id = m.product_id left join product_pos x on x.product_id = p.id where m.created_at >= :f and m.created_at < :t "
            + "and (cast(:p as uuid) is null or m.product_id = cast(:p as uuid)) order by m.created_at desc, m.id limit :n")
        .param("f", java.sql.Timestamp.from(f.atStartOfDay(IST).toInstant())).param("t", java.sql.Timestamp.from(t.plusDays(1).atStartOfDay(IST).toInstant()))
        .param("p", productId == null ? null : productId.toString()).param("n", CAP + 1)
        .query((rs, i) -> new Move(rs.getTimestamp(1).toInstant(), rs.getObject(2, UUID.class), rs.getString(3),
            blank(rs.getString(4)) ? rs.getString(5) : rs.getString(4), rs.getString(10), rs.getInt(6), rs.getString(7), rs.getObject(8, UUID.class),
            rs.getObject(9, UUID.class))).list();
    boolean cut = moves.size() > CAP;
    if (cut) moves = moves.subList(0, CAP);
    Map<UUID, String> refs = references.of(moves.stream().map(Move::refId).filter(Objects::nonNull).distinct().toList());
    Map<UUID, String> people = names(moves.stream().map(Move::actorId).filter(Objects::nonNull).distinct().toList());

    record Sum(String name, String pack, String weighedUnit, long[] v) {
      Object at(int col) { return StockQuantity.cell(v[col], weighedUnit); }
    }
    Map<UUID, Sum> byItem = new LinkedHashMap<>();
    long[] tot = new long[6], grams = new long[6]; // pieces and weights are never added together
    for (Move m : moves) {
      Sum s = byItem.computeIfAbsent(m.productId(), k -> new Sum(m.name(), m.pack(), m.weighedUnit(), new long[6]));
      int col = switch (m.reason() == null ? "" : m.reason()) {
        case "PURCHASE" -> 0;
        case "PURCHASE_RETURN" -> 1;
        case "POS_SALE", "POS_RETURN", "ORDER", "ORDER_RETURN", "CANCEL" -> 2;
        case "STOCK_REMOVED", "EXPIRY_WRITE_OFF" -> 3;
        default -> 4;
      };
      long v = col >= 1 && col <= 3 ? -m.delta() : m.delta();
      s.v()[col] += v;
      s.v()[5] += m.delta();
      long[] sum = m.weighedUnit() == null ? tot : grams;
      sum[col] += v;
      sum[5] += m.delta();
    }
    List<Sum> sums = new ArrayList<>(byItem.values());
    sums.sort((a, c) -> String.CASE_INSENSITIVE_ORDER.compare(a.name(), c.name()));
    Object[] all = new Object[6];
    for (int i = 0; i < 6; i++) all[i] = StockQuantity.total(tot[i], grams[i]);
    List<List<Object>> items = new ArrayList<>();
    for (Sum s : sums) items.add(row(s.name(), s.pack(), s.at(0), s.at(1), s.at(2), s.at(3), s.at(4), s.at(5)));

    String title = productId == null ? "Stock movement" : "Stock movement - " + (sums.isEmpty() ? "product" : sums.getFirst().name());
    var b = ReportDoc.builder(title, shopName(), ReportExports.period(f, t));
    b.facts("", List.of(new Fact("Movements", moves.size()), new Fact("Products", sums.size()), new Fact("Purchased in", all[0]),
        new Fact("Returned to supplier", all[1]), new Fact("Sold out", all[2]), new Fact("Destroyed", all[3]), new Fact("Other changes", all[4]),
        new Fact("Net change", all[5])));
    b.table("Item-wise summary", List.of(text("Product"), text("Pack"), num("Purchased in"), num("Returned to supplier"), num("Sold out"),
            num("Destroyed"), num("Other (+/-)"), num("Net change")),
        items, row("TOTAL", "", all[0], all[1], all[2], all[3], all[4], all[5]));
    List<List<Object>> rows = new ArrayList<>();
    for (Move m : moves) {
      rows.add(row(when(m.at()), m.name(), m.pack(), (m.delta() > 0 ? "+" : "") + StockQuantity.text(m.delta(), m.weighedUnit()), reason(m.reason()),
          m.refId() == null ? "" : refs.getOrDefault(m.refId(), ""), m.actorId() == null ? "" : people.getOrDefault(m.actorId(), "")));
    }
    b.table("Movements", List.of(text("Date"), text("Product"), text("Pack"), num("Change"), text("Reason"), text("Ref"), text("By")), rows, null);
    b.note("Destroyed = damaged, expired, stolen or used stock. Other = stock counts and corrections. Sold out = counter and online sales less returns and cancelled orders. ");
    if (cut) b.note(CUT);
    return new Export(b.build(), "STOCK_MOVEMENT_" + f + (f.equals(t) ? "" : "_" + t));
  }

  private static String reason(String r) {
    if (r == null) return "";
    return switch (r) {
      case "PURCHASE" -> "Purchase";
      case "PURCHASE_RETURN" -> "Sent back to supplier";
      case "POS_SALE" -> "Counter sale";
      case "POS_RETURN" -> "Counter return";
      case "ORDER" -> "Online order";
      case "ORDER_RETURN" -> "Online return";
      case "CANCEL" -> "Order cancelled";
      case "RESTOCK" -> "Stock added";
      case "ADJUST" -> "Adjustment";
      case "STOCK_TAKE" -> "Stock count";
      case "EXPIRY_WRITE_OFF" -> "Expired - written off";
      case "STOCK_REMOVED" -> "Destroyed / removed";
      case "DEFECTIVE_REVIEW_RESTOCK" -> "Defective - put back";
      default -> r.replace('_', ' ').toLowerCase(Locale.ROOT);
    };
  }

  // ================================================================== purchases

  /** The purchase register, line by line. */
  public Export purchaseRegister(LocalDate from, LocalDate to, UUID supplierId, UUID productId, BigDecimal gstRate) {
    var all = all(p -> purchases.register(from, to, supplierId, productId, gstRate, p, 50));
    var b = ReportDoc.builder("Purchase register", shopName(), periodOrAll(from, to));
    List<List<Object>> rows = new ArrayList<>();
    long[] t = new long[7];
    for (var r : all.items()) {
      long[] v = {r.discountPaise(), r.taxablePaise(), r.cgstPaise(), r.sgstPaise(), r.igstPaise(), r.cessPaise(), r.lineTotalPaise()};
      for (int i = 0; i < v.length; i++) t[i] += v[i];
      rows.add(row(ReportExports.day(r.invoiceDate()), r.invoiceNo(), r.supplierName(), r.productName(), r.freeQty() > 0
          ? StockQuantity.text(r.qty(), r.weighedUnit()) + " + " + StockQuantity.text(r.freeQty(), r.weighedUnit()) + " free"
          : StockQuantity.cell(r.qty(), r.weighedUnit()),
          paise(r.weighedUnit() == null || r.unitCostPaise() == null ? r.unitCostPaise() : r.unitCostPaise().movePointRight(3)), money(r.discountPaise()), money(r.taxablePaise()), pct(r.gstPercent()), money(r.cgstPaise()),
          money(r.sgstPaise()), money(r.igstPaise()), money(r.cessPaise()), money(r.lineTotalPaise())));
    }
    b.table("", List.of(text("Date"), text("Invoice"), text("Supplier"), text("Product"), num("Qty"), num("Rate"), num("Discount"), num("Taxable"),
            num("GST %"), num("CGST"), num("SGST"), num("IGST"), num("Cess"), num("Total")), rows,
        row("TOTAL", "", "", "", "", "", money(t[0]), money(t[1]), "", money(t[2]), money(t[3]), money(t[4]), money(t[5]), money(t[6])));
    if (all.truncated()) b.note(CUT);
    b.note(PER_KG);
    return new Export(b.build(), "PURCHASE_REGISTER" + datePart(from, to));
  }

  /** Input GST by mode and rate. */
  public Export inputGst(LocalDate from, LocalDate to) {
    var r = purchases.inputGst(from, to);
    var b = ReportDoc.builder("Input GST (purchases)", shopName(), ReportExports.period(r.from(), r.to()));
    List<List<Object>> rows = new ArrayList<>();
    for (var l : r.lines()) {
      rows.add(row(l.gstMode(), pct(l.gstPercent()), money(l.taxablePaise()), money(l.cgstPaise()), money(l.sgstPaise()), money(l.igstPaise()),
          money(l.cessPaise()), money(l.creditablePaise()), money(l.nonCreditablePaise())));
    }
    b.table("", List.of(text("GST mode"), num("GST %"), num("Taxable"), num("CGST"), num("SGST"), num("IGST"), num("Cess"), num("Creditable"),
            num("Not creditable")), rows, row("TOTAL", "", money(r.taxablePaise()), money(r.cgstPaise()), money(r.sgstPaise()), money(r.igstPaise()),
        money(r.cessPaise()), money(r.creditablePaise()), money(r.nonCreditablePaise())));
    return new Export(b.build(), "INPUT_GST_" + r.from() + "_" + r.to());
  }

  /** Purchase discounts by supplier. */
  public Export purchaseDiscounts(LocalDate from, LocalDate to) {
    var r = purchases.discounts(from, to);
    var b = ReportDoc.builder("Purchase discounts", shopName(), ReportExports.period(r.from(), r.to()));
    List<List<Object>> rows = new ArrayList<>();
    long n = 0;
    for (PurchaseReportRepository.DiscountRow d : r.bySupplier()) {
      n += d.purchaseCount();
      rows.add(row(d.supplierName(), d.purchaseCount(), money(d.grossPaise()), money(d.lineDiscountPaise()), money(d.docDiscountPaise()),
          money(d.lineDiscountPaise() + d.docDiscountPaise())));
    }
    b.table("By supplier", List.of(text("Supplier"), num("Purchases"), num("Gross"), num("Line discount"), num("Bill discount"), num("Total discount")),
        rows, row("TOTAL", n, money(r.grossPaise()), money(r.lineDiscountPaise()), money(r.docDiscountPaise()),
            money(r.lineDiscountPaise() + r.docDiscountPaise())));
    return new Export(b.build(), "PURCHASE_DISCOUNTS_" + r.from() + "_" + r.to());
  }

  /** What suppliers are owed by age (sundry creditors). */
  public Export ageing(LocalDate asOf) {
    var r = purchases.ageing(asOf);
    var b = ReportDoc.builder("Supplier dues by age (sundry creditors)", shopName(), "As on " + ReportExports.day(r.asOf()));
    List<List<Object>> rows = new ArrayList<>();
    for (var a : r.bySupplier()) {
      rows.add(row(a.supplierName(), money(a.days0to30Paise()), money(a.days31to60Paise()), money(a.days61PlusPaise()), money(a.creditPaise()),
          money(a.totalDuePaise())));
    }
    b.table("", List.of(text("Supplier"), num("0-30 days"), num("31-60 days"), num("61+ days"), num("Credit"), num("Total due")), rows,
        row("TOTAL", money(r.days0to30Paise()), money(r.days31to60Paise()), money(r.days61PlusPaise()), money(r.creditPaise()), money(r.totalDuePaise())));
    return new Export(b.build(), "SUPPLIER_AGEING_" + r.asOf());
  }

  // ================================================================== money

  /** Expenses with the same filters as the screen, and the totals by head. */
  public Export expenses(UUID headId, UUID moneyAccountId, LocalDate from, LocalDate to, boolean includeCancelled) {
    Instant f = from == null ? null : from.atStartOfDay(IST).toInstant();
    Instant t = to == null ? null : to.plusDays(1).atStartOfDay(IST).toInstant();
    var first = expenses.list(headId, moneyAccountId, f, t, includeCancelled, 0, 50);
    var all = all(p -> p == 0 ? first.expenses() : expenses.list(headId, moneyAccountId, f, t, includeCancelled, p, 50).expenses());
    var b = ReportDoc.builder("Expenses", shopName(), periodOrAll(from, to));
    List<List<Object>> heads = new ArrayList<>();
    long count = 0;
    for (ExpenseRepository.HeadTotal h : first.byHead()) {
      count += h.count();
      heads.add(row(h.headName(), h.count(), money(h.totalPaise())));
    }
    b.table("By expense type", List.of(text("Expense type"), num("Entries"), num("Amount")), heads, row("TOTAL", count, money(first.totalPaise())));
    List<List<Object>> rows = new ArrayList<>();
    for (var e : all.items()) {
      rows.add(row(when(e.paidAt()), e.headName(), e.staffName() != null ? e.staffName() : e.paidTo(), e.accountName(), e.reference(), e.note(),
          e.voidedAt() == null ? "" : "Cancelled", money(e.amountPaise())));
    }
    b.table("Entries", List.of(text("Paid on"), text("Expense type"), text("Paid to"), text("From account"), text("Reference"), text("Note"),
        text("Status"), num("Amount")), rows, row("TOTAL", "", "", "", "", "", "", money(first.totalPaise())));
    if (all.truncated()) b.note(CUT);
    return new Export(b.build(), "EXPENSES" + datePart(from, to));
  }

  /** One money account's book with the opening and running balance. */
  public Export accountBook(UUID account, LocalDate from, LocalDate to) {
    LocalDate t = to != null ? to : today();
    LocalDate f = from != null ? from : t.minusDays(29);
    var first = bank.book(account, from, to, 0, 50);
    var all = all(p -> p == 0 ? first.lines() : bank.book(account, from, to, p, 50).lines());
    var b = ReportDoc.builder("Account book - " + first.accountName(), shopName(), ReportExports.period(f, t));
    long in = 0, out = 0, closing = first.openingBalancePaise();
    List<List<Object>> rows = new ArrayList<>();
    rows.add(row(ReportExports.day(f), "Opening balance", "", "", null, null, money(first.openingBalancePaise())));
    for (BankReportRepository.BookRow r : all.items()) {
      boolean incoming = "IN".equalsIgnoreCase(r.direction()) || "CREDIT".equalsIgnoreCase(r.direction());
      if (incoming) in += r.amountPaise();
      else out += r.amountPaise();
      closing = r.balancePaise();
      rows.add(row(when(r.at()), r.description(), r.type(), r.sourceType() == null ? "Manual" : r.sourceType(), incoming ? money(r.amountPaise()) : null,
          incoming ? null : money(r.amountPaise()), money(r.balancePaise())));
    }
    b.facts("", List.of(new Fact("Opening balance", money(first.openingBalancePaise())), new Fact("Money in", money(in)), new Fact("Money out",
        money(out)), new Fact("Closing balance", money(closing))));
    b.table("", List.of(text("Date"), text("Details"), text("Type"), text("From"), num("In"), num("Out"), num("Balance")), rows,
        row("CLOSING", "", "", "", money(in), money(out), money(closing)));
    if (all.truncated()) b.note(CUT);
    return new Export(b.build(), "ACCOUNT_BOOK_" + f + "_" + t);
  }

  /** Money received and paid back per account and method. */
  public Export bankReceipts(LocalDate from, LocalDate to) {
    LocalDate t = to != null ? to : today();
    LocalDate f = from != null ? from : t.minusDays(29);
    var all = all(p -> bank.receipts(from, to, p, 50));
    var b = ReportDoc.builder("Receipts by account", shopName(), ReportExports.period(f, t));
    List<List<Object>> rows = new ArrayList<>();
    long n = 0, g = 0, r = 0, net = 0;
    for (BankReportRepository.ReceiptRow x : all.items()) {
      n += x.receipts();
      g += x.grossPaise();
      r += x.refundedPaise();
      net += x.netPaise();
      rows.add(row(x.accountName(), x.accountKind(), x.method(), x.receipts(), money(x.grossPaise()), money(x.refundedPaise()), money(x.netPaise())));
    }
    b.table("", List.of(text("Account"), text("Kind"), text("Method"), num("Receipts"), num("Received"), num("Refunded"), num("Net")), rows,
        row("TOTAL", "", "", n, money(g), money(r), money(net)));
    if (all.truncated()) b.note(CUT);
    return new Export(b.build(), "RECEIPTS_BY_ACCOUNT_" + f + "_" + t);
  }

  // ================================================================== staff

  /** The attendance register of a month (P present, A absent, H half day, - not employed). */
  public Export payrollRegister(String month) {
    YearMonth m;
    try {
      m = month == null || month.isBlank() ? null : YearMonth.parse(month.strip());
    } catch (DateTimeParseException e) {
      throw ApiException.validation("month", "must look like 2026-12");
    }
    var r = payroll.register(m);
    var b = ReportDoc.builder("Attendance and salary register", shopName(), r.month());
    List<Col> cols = new ArrayList<>(List.of(text("Worker"), text("Role")));
    for (int d = 1; d <= r.daysInMonth(); d++) cols.add(text(Integer.toString(d)));
    cols.addAll(List.of(num("P"), num("A"), num("H"), num("Earned")));
    List<List<Object>> rows = new ArrayList<>();
    for (var w : r.rows()) {
      List<Object> x = row(w.name() + (w.active() ? "" : " (left)"), w.role());
      for (int d = 0; d < r.daysInMonth(); d++) x.add(d < w.days().size() ? w.days().get(d) : "");
      x.addAll(List.of(w.presentDays(), w.absentDays(), w.halfDays(), money(w.earnedPaise())));
      rows.add(x);
    }
    List<Object> total = row("TOTAL", "");
    for (int d = 0; d < r.daysInMonth(); d++) total.add("");
    total.addAll(List.of(r.presentDays(), r.absentDays(), r.halfDays(), money(r.earnedPaise())));
    b.table("", cols, rows, total);
    b.note("P = present, A = absent, H = half day, - = not working here that day.");
    return new Export(b.build(), "STAFF_REGISTER_" + r.month());
  }

  /** Counter shifts, newest first. */
  public Export shifts(UUID cashierId) {
    var all = all(p -> shifts.list(cashierId, p, 50));
    Map<UUID, String> people = names(all.items().stream().map(ShiftService.ShiftView::cashierId).distinct().toList());
    var b = ReportDoc.builder("Counter shifts", shopName(), "As on " + ReportExports.day(today()));
    List<List<Object>> rows = new ArrayList<>();
    long v = 0;
    for (var s : all.items()) {
      if (s.variancePaise() != null) v += s.variancePaise();
      rows.add(row(people.getOrDefault(s.cashierId(), ""), when(s.openedAt()), s.open() ? "Open" : when(s.closedAt()), money(s.openingFloatPaise()),
          money(s.expectedCashPaise()), money(s.countedCashPaise()), money(s.variancePaise()), s.note()));
    }
    b.table("", List.of(text("Cashier"), text("Opened"), text("Closed"), num("Opening cash"), num("Expected cash"), num("Counted cash"),
        num("Short (-) / over"), text("Note")), rows, row("TOTAL", "", "", null, null, null, money(v), ""));
    if (all.truncated()) b.note(CUT);
    return new Export(b.build(), "COUNTER_SHIFTS_" + today());
  }

  /** The audit log with the same filters as the screen. */
  public Export auditLog(UUID actorId, String action, String entity, String entityId, LocalDate from, LocalDate to) {
    var all = all(p -> audit.search(actorId, action, entity, entityId, from, to, p, 50));
    var b = ReportDoc.builder("Audit log", shopName(), periodOrAll(from, to));
    List<List<Object>> rows = new ArrayList<>();
    for (var r : all.items()) rows.add(row(when(r.at()), r.actorName(), r.action(), r.entity(), r.change()));
    b.table("", List.of(text("When"), text("Who"), text("Action"), text("What"), text("Change")), rows, null);
    if (all.truncated()) b.note(CUT);
    return new Export(b.build(), "AUDIT_LOG" + datePart(from, to));
  }

  // ================================================================== helpers

  /** Rows read page by page, at most {@link #CAP}. */
  record Rows<T>(List<T> items, boolean truncated) {}

  static <T> Rows<T> all(IntFunction<Page<T>> page) {
    List<T> out = new ArrayList<>();
    for (int p = 0; ; p++) {
      Page<T> pg = page.apply(p);
      out.addAll(pg.items());
      if (out.size() > CAP) return new Rows<>(out.subList(0, CAP), true);
      if (!pg.hasMore() || pg.items().isEmpty()) return new Rows<>(out, false);
    }
  }

  private static <T> List<T> cap(List<T> l) { return l.size() > CAP ? l.subList(0, CAP) : l; }

  private Map<UUID, String> names(Collection<UUID> ids) {
    if (ids.isEmpty()) return Map.of();
    Map<UUID, String> m = new HashMap<>();
    jdbc.sql("select id, coalesce(nullif(name, ''), coalesce(mobile, '')) from users where id in (:ids)").param("ids", ids)
        .query(rs -> { m.put(rs.getObject(1, UUID.class), rs.getString(2)); });
    return m;
  }

  private String shopName() { return shop.get().shopName(); }

  private LocalDate today() { return LocalDate.ofInstant(clock.instant(), IST); }

  private static boolean blank(String s) { return s == null || s.isBlank(); }

  static String when(Instant at) { return at == null ? "" : WHEN.format(at.atZone(IST)); }

  private static String percent(Double p) { return p == null ? "" : String.format(Locale.ROOT, "%.1f%%", p); }

  private static String pct(BigDecimal p) { return p == null ? "" : p.stripTrailingZeros().toPlainString() + "%"; }

  private static ReportDoc.Money paise(BigDecimal p) { return p == null ? null : money(p.setScale(0, RoundingMode.HALF_UP).longValue()); }

  private static String qty(long q, boolean weighed) {
    return weighed ? String.format(Locale.ROOT, "%.3f kg", q / 1000.0) : Long.toString(q);
  }

  private static String pays(List<SalesRegisterService.PayAmount> ps) {
    StringBuilder s = new StringBuilder();
    for (var p : ps) {
      if (!s.isEmpty()) s.append(", ");
      s.append(p.mode()).append(' ').append(String.format(Locale.ROOT, "%.2f", p.amountPaise() / 100.0));
    }
    return s.toString();
  }

  private static String sourceLabel(String src) {
    return switch (src == null ? "ALL" : src) {
      case "POS" -> " - counter bills";
      case "ONLINE" -> " - online orders";
      default -> "";
    };
  }

  private static String periodOrAll(LocalDate from, LocalDate to) { return from == null && to == null ? "All dates" : ReportExports.period(from, to); }

  private static String datePart(LocalDate from, LocalDate to) {
    return (from == null ? "" : "_" + from) + (to == null || to.equals(from) ? "" : "_" + to);
  }
}
