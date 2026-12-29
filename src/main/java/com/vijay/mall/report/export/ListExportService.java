package com.vijay.mall.report.export;

import static com.vijay.mall.common.export.ReportDoc.money;
import static com.vijay.mall.common.export.ReportDoc.num;
import static com.vijay.mall.common.export.ReportDoc.row;
import static com.vijay.mall.common.export.ReportDoc.text;
import static com.vijay.mall.report.export.ReportExportService.CAP;
import static com.vijay.mall.report.export.ReportExportService.CUT;
import static com.vijay.mall.report.export.ReportExportService.all;
import static com.vijay.mall.report.export.ReportExportService.when;

import com.vijay.mall.catalog.app.CatalogService;
import com.vijay.mall.catalog.domain.AdminCategory;
import com.vijay.mall.catalog.domain.AdminProduct;
import com.vijay.mall.common.StockQuantity;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.export.ReportDoc;
import com.vijay.mall.common.export.ReportDoc.Col;
import com.vijay.mall.common.export.ReportDoc.Fact;
import com.vijay.mall.common.export.ReportExports;
import com.vijay.mall.common.tax.ProductGst;
import com.vijay.mall.customers.app.CustomerAdminService;
import com.vijay.mall.flash.app.FlashReportService;
import com.vijay.mall.order.app.OrderService;
import com.vijay.mall.order.domain.OrderViews;
import com.vijay.mall.party.app.PartyService;
import com.vijay.mall.party.infra.PartyRepository;
import com.vijay.mall.payment.app.BankReportService;
import com.vijay.mall.payment.app.PaymentService;
import com.vijay.mall.payment.app.SettlementService;
import com.vijay.mall.payroll.app.PayrollService;
import com.vijay.mall.pos.app.BillWhatsAppService;
import com.vijay.mall.pos.app.CreditService;
import com.vijay.mall.pos.app.PosCatalogService;
import com.vijay.mall.pos.app.ShopService;
import com.vijay.mall.pos.domain.InvoiceNumbers;
import com.vijay.mall.promotion.app.PromotionService;
import com.vijay.mall.purchasing.app.PurchaseReturnService;
import com.vijay.mall.purchasing.app.PurchaseService;
import com.vijay.mall.purchasing.app.SupplierCreditService;
import com.vijay.mall.purchasing.app.SupplierService;
import com.vijay.mall.purchasing.domain.Rounding;
import com.vijay.mall.referral.ReferralService;
import com.vijay.mall.report.export.ReportExportService.Export;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The lists of the admin pages (accounts, purchases, orders, customers, stock and so on) as downloadable documents, with the filters of
 * the page and every row, at most {@link ReportExportService#CAP}.
 */
@Service
@Transactional(readOnly = true)
public class ListExportService {
  private static final Set<String> PAYMENTS = Set.of("RECEIVED", "PAID_OUT", "REVERSAL", "BILL_PAYMENT", "SUPPLIER_REFUND", "PAYMENT", "REPAYMENT");

  private final ShopService shop;
  private final Clock clock;
  private final PartyService parties;
  private final PurchaseService purchases;
  private final PurchaseReturnService returns;
  private final SupplierService suppliers;
  private final SupplierCreditService supplierCredit;
  private final CustomerAdminService customers;
  private final CreditService credit;
  private final OrderService orders;
  private final CatalogService catalog;
  private final PosCatalogService posCatalog;
  private final PaymentService payments;
  private final BankReportService bank;
  private final SettlementService settlements;
  private final FlashReportService flash;
  private final BillWhatsAppService bills;
  private final ReferralService referrals;
  private final PromotionService promotions;
  private final PayrollService payroll;

  /** Creates the service. */
  public ListExportService(ShopService shop, Clock clock, PartyService parties, PurchaseService purchases, PurchaseReturnService returns,
                           SupplierService suppliers, SupplierCreditService supplierCredit, CustomerAdminService customers, CreditService credit,
                           OrderService orders, CatalogService catalog, PosCatalogService posCatalog, PaymentService payments, BankReportService bank,
                           SettlementService settlements, FlashReportService flash, BillWhatsAppService bills, ReferralService referrals,
                           PromotionService promotions, PayrollService payroll) {
    this.shop = shop;
    this.clock = clock;
    this.parties = parties;
    this.purchases = purchases;
    this.returns = returns;
    this.suppliers = suppliers;
    this.supplierCredit = supplierCredit;
    this.customers = customers;
    this.credit = credit;
    this.orders = orders;
    this.catalog = catalog;
    this.posCatalog = posCatalog;
    this.payments = payments;
    this.bank = bank;
    this.settlements = settlements;
    this.flash = flash;
    this.bills = bills;
    this.referrals = referrals;
    this.promotions = promotions;
    this.payroll = payroll;
  }

  // ================================================================== customer and supplier accounts

  /** Accounts with the filters of the page. */
  public Export parties(String type, String standing, String q) {
    var all = all(p -> parties.list(type, standing, q, p, 50));
    String title = switch (standing == null ? "" : standing.strip().toUpperCase(Locale.ROOT)) {
      case "DEBTOR" -> "Debtors (they have to pay you)";
      case "CREDITOR" -> "Creditors (you have to pay them)";
      case "ADVANCE" -> "Advances not used yet";
      default -> "All accounts";
    } + who(type);
    var b = doc(title, asOn());
    long dr = 0, cr = 0, pending = 0, advance = 0;
    List<List<Object>> rows = new ArrayList<>();
    for (var p : all.items()) {
      boolean owes = p.balancePaise() > 0;
      if (owes) dr += p.balancePaise();
      else cr -= p.balancePaise();
      pending += p.pendingPaise();
      advance += p.advancePaise();
      rows.add(row(p.name(), type(p.type()), p.mobile(), p.gstin(), money(p.pendingPaise()), money(p.advancePaise()), owes ? money(p.balancePaise()) : null,
          p.balancePaise() < 0 ? money(-p.balancePaise()) : null));
    }
    b.facts("", List.of(new Fact("Accounts", rows.size()), new Fact("They have to pay you", money(dr)), new Fact("You have to pay them", money(cr))));
    b.table("", List.of(text("Name"), text("Type"), text("Mobile"), text("GSTIN"), num("Pending bills"), num("Advance"), num("To receive (Dr)"),
        num("To pay (Cr)")), rows, row("TOTAL", "", "", "", money(pending), money(advance), money(dr), money(cr)));
    return done(b, all.truncated(), q, "ACCOUNTS" + (blank(standing) ? "" : "_" + standing.strip().toUpperCase(Locale.ROOT)) + "_" + today());
  }

  /** Every bill still pending. */
  public Export pendingBills(String type) {
    List<PartyRepository.PendingBill> found = parties.pending(type, null, CAP + 1);
    boolean cut = found.size() > CAP;
    if (cut) found = found.subList(0, CAP);
    var b = doc("Pending bills" + who(type), asOn());
    long in = 0, out = 0;
    List<List<Object>> rows = new ArrayList<>();
    for (var x : found) {
      boolean customer = PartyService.CUSTOMER.equals(x.partyType());
      if (customer) in += x.pendingPaise();
      else out += x.pendingPaise();
      rows.add(row(ReportExports.day(x.date()), x.partyName(), type(x.partyType()), x.partyMobile(), x.billNo(), ReportExports.day(x.dueDate()),
          money(x.totalPaise()), customer ? money(x.pendingPaise()) : null, customer ? null : money(x.pendingPaise())));
    }
    b.facts("", List.of(new Fact("Bills", rows.size()), new Fact("Customers have to pay", money(in)), new Fact("You have to pay suppliers", money(out))));
    b.table("", List.of(text("Date"), text("Name"), text("Type"), text("Mobile"), text("Bill no."), text("Pay by"), num("Bill total"), num("To receive"),
        num("To pay")), rows, row("TOTAL", "", "", "", "", "", "", money(in), money(out)));
    return done(b, cut, null, "PENDING_BILLS_" + today());
  }

  /** Money received from and paid to customers and suppliers. */
  public Export daily(LocalDate from, LocalDate to) {
    var d = parties.daily(from, to, CAP);
    var b = doc("Received and paid - customers and suppliers", ReportExports.period(d.from(), d.to()));
    b.facts("", List.of(new Fact("Total received", money(d.receivedPaise())), new Fact("Total paid", money(d.paidPaise()))));
    List<List<Object>> modes = new ArrayList<>();
    for (var m : d.byMode()) modes.add(row(m.mode(), money(m.receivedPaise()), money(m.paidPaise())));
    b.table("By payment mode", List.of(text("Mode"), num("Received"), num("Paid")), modes, row("TOTAL", money(d.receivedPaise()), money(d.paidPaise())));
    List<List<Object>> rows = new ArrayList<>();
    for (var m : d.rows()) {
      boolean in = "IN".equals(m.direction());
      String source = switch (m.source()) {
        case "VOUCHER" -> m.cancelled() ? "Voucher (cancelled)" : "Voucher";
        case "UDHAR" -> "Udhar repayment";
        case "PURCHASE" -> "Paid on a purchase bill";
        case "SUPPLIER_REFUND" -> "Refund received";
        default -> m.source();
      };
      rows.add(row(when(m.at()), m.partyName(), type(m.partyType()), source, m.refNo(), m.mode(), m.byName(), in ? money(m.amountPaise()) : null,
          in ? null : money(m.amountPaise())));
    }
    b.table("Entries", List.of(text("Date"), text("Name"), text("Type"), text("Entry"), text("Ref no."), text("Mode"), text("By"), num("Received"), num("Paid")),
        rows, row("TOTAL", "", "", "", "", "", "", money(d.receivedPaise()), money(d.paidPaise())));
    b.note("Bills paid at the till are in the day book.");
    return done(b, d.cut(), null, "RECEIVED_AND_PAID_" + d.from() + "_" + d.to());
  }

  /** One party's account: every entry with the running balance, or only the money received and paid. */
  public Export partyStatement(String type, UUID id, LocalDate from, LocalDate to, boolean paymentsOnly) {
    var l = parties.ledger(type, id, from, to, CAP);
    var p = l.party();
    boolean customer = PartyService.CUSTOMER.equals(p.type());
    var b = doc((paymentsOnly ? "Payment history - " : "Account statement - ") + p.name(), ReportExports.period(l.from(), l.to()));
    List<Fact> who = new ArrayList<>(List.of(new Fact("Account", type(p.type())), new Fact("Mobile", p.mobile())));
    if (!blank(p.address())) who.add(new Fact("Address", p.address()));
    if (!customer) who.add(new Fact("GSTIN", !blank(p.gstin()) ? p.gstin() : p.unregistered() ? "Unregistered" : ""));
    b.facts("", who);
    List<List<Object>> rows = new ArrayList<>();
    if (paymentsOnly) {
      long in = 0, out = 0;
      for (var r : l.rows()) {
        // of a bill only what was paid on the spot, of a return only what was paid back
        long got = PAYMENTS.contains(r.kind()) || "BILL".equals(r.kind()) ? r.creditPaise() : 0;
        long gave = PAYMENTS.contains(r.kind()) || "RETURN".equals(r.kind()) ? r.debitPaise() : 0;
        if (got == 0 && gave == 0) continue;
        in += got;
        out += gave;
        rows.add(row(when(r.at()), "BILL".equals(r.kind()) ? "Paid with the bill" : "RETURN".equals(r.kind()) ? "Paid back for a return" : entry(r.kind()),
            r.refNo(), r.mode(), r.note(), got == 0 ? null : money(got), gave == 0 ? null : money(gave)));
      }
      b.facts("Totals", List.of(new Fact("Payments", rows.size()), new Fact("Received", money(in)), new Fact("Paid", money(out)),
          new Fact("Balance now", balance(p.balancePaise()))));
      b.table("", List.of(text("Date"), text("Entry"), text("Ref no."), text("Mode"), text("Note"), num("Received"), num("Paid")), rows,
          row("TOTAL", "", "", "", "", money(in), money(out)));
    } else {
      b.facts("Totals", List.of(new Fact("Opening balance", balance(l.openingPaise())), new Fact("Total debit", money(l.debitPaise())),
          new Fact("Total credit", money(l.creditPaise())), new Fact("Closing balance", balance(l.closingPaise()))));
      rows.add(row(ReportExports.day(l.from()), "Opening balance", "", "", "", null, null, balance(l.openingPaise())));
      for (var r : l.rows()) {
        rows.add(row(when(r.at()), entry(r.kind()), r.refNo(), r.mode(), r.note(), r.debitPaise() == 0 ? null : money(r.debitPaise()),
            r.creditPaise() == 0 ? null : money(r.creditPaise()), balance(r.balancePaise())));
      }
      b.table("", List.of(text("Date"), text("Entry"), text("Ref no."), text("Mode"), text("Note"), num("Debit"), num("Credit"), num("Balance")), rows,
          row("CLOSING", "", "", "", "", money(l.debitPaise()), money(l.creditPaise()), balance(l.closingPaise())));
      List<List<Object>> open = new ArrayList<>();
      long due = 0;
      for (var x : parties.pending(p.type(), id, CAP)) {
        due += x.pendingPaise();
        open.add(row(ReportExports.day(x.date()), x.billNo(), ReportExports.day(x.dueDate()), money(x.totalPaise()), money(x.pendingPaise())));
      }
      if (!open.isEmpty()) {
        b.table("Bills pending today", List.of(text("Date"), text("Bill no."), text("Pay by"), num("Bill total"), num("Pending")), open,
            row("TOTAL", "", "", "", money(due)));
      }
      b.note("Dr: " + (customer ? "the customer" : "the supplier") + " has to pay the shop. Cr: the shop has to pay " + (customer ? "the customer." : "the supplier."));
    }
    return done(b, l.cut(), null, (paymentsOnly ? "PAYMENTS_" : "STATEMENT_") + file(p.name()) + "_" + l.from() + "_" + l.to());
  }

  /** One customer's udhar ledger, newest first. */
  public Export creditLedger(UUID customerId) {
    var a = credit.account(customerId);
    var all = all(p -> credit.ledger(customerId, p, 50));
    var b = doc("Udhar ledger - " + (blank(a.name()) ? a.mobile() : a.name()), asOn());
    b.facts("", List.of(new Fact("Mobile", a.mobile()), new Fact("Balance", money(a.balancePaise())), new Fact("Limit", money(a.limitPaise())),
        new Fact("Available", money(a.availablePaise()))));
    List<List<Object>> rows = new ArrayList<>();
    for (var e : all.items()) {
      rows.add(row(when(e.at()), entry(e.kind()), e.refNo(), e.note(), e.deltaPaise() > 0 ? money(e.deltaPaise()) : null,
          e.deltaPaise() < 0 ? money(-e.deltaPaise()) : null, money(e.balanceAfterPaise())));
    }
    b.table("", List.of(text("Date"), text("Entry"), text("Ref no."), text("Note"), num("Added"), num("Reduced"), num("Balance")), rows, null);
    return done(b, all.truncated(), null, "UDHAR_LEDGER_" + file(blank(a.name()) ? a.mobile() : a.name()) + "_" + today());
  }

  // ================================================================== purchases

  /** Purchases with the filters of the page. */
  public Export purchases(String paymentStatus, UUID supplierId, String supplier, boolean overdue, LocalDate from, LocalDate to) {
    var filter = purchases.filter(paymentStatus, supplierId, supplier, overdue, from, to);
    var all = all(p -> purchases.list(filter, p, 50, Rounding.EXACT));
    var b = doc("Purchases" + (overdue ? " - overdue" : blank(paymentStatus) ? "" : " - " + paymentStatus.strip().toLowerCase(Locale.ROOT)), periodOrAll(from, to));
    long total = 0, paid = 0, returned = 0, due = 0;
    List<List<Object>> rows = new ArrayList<>();
    for (var x : all.items()) {
      total += x.totalCostPaise();
      paid += x.paidPaise();
      returned += x.returnedPaise();
      due += x.duePaise();
      rows.add(row(ReportExports.day(x.invoiceDate()), x.supplierName(), x.invoiceNo(), x.items().size(), money(x.totalCostPaise()), money(x.paidPaise()),
          money(x.returnedPaise()), money(x.duePaise()), x.overdue() ? "OVERDUE" : x.paymentStatus(), ReportExports.day(x.dueDate())));
    }
    b.facts("", List.of(new Fact("Purchases", rows.size()), new Fact("Total", money(total)), new Fact("Paid", money(paid)), new Fact("Still to pay", money(due))));
    b.table("", List.of(text("Invoice date"), text("Supplier"), text("Invoice"), num("Items"), num("Total"), num("Paid"), num("Returned"), num("Due"),
        text("Status"), text("Pay by")), rows, row("TOTAL", "", "", "", money(total), money(paid), money(returned), money(due), "", ""));
    return done(b, all.truncated(), supplier, "PURCHASES" + dates(from, to));
  }

  /** Goods sent back to suppliers (debit notes). */
  public Export purchaseReturns(UUID supplierId, LocalDate from, LocalDate to) {
    var all = all(p -> returns.list(null, supplierId, from, to, p, 50));
    var b = doc("Purchase returns (debit notes)", periodOrAll(from, to));
    long taxable = 0, gst = 0, total = 0;
    List<List<Object>> rows = new ArrayList<>();
    for (var x : all.items()) {
      long tax = x.cgstPaise() + x.sgstPaise() + x.igstPaise() + x.cessPaise();
      taxable += x.taxablePaise();
      gst += tax;
      total += x.totalPaise();
      rows.add(row(when(x.createdAt()), x.noteNo(), x.supplierName(), x.invoiceNo(), x.reason(), money(x.taxablePaise()), money(tax), money(x.totalPaise())));
    }
    b.table("", List.of(text("Date"), text("Debit note"), text("Supplier"), text("Invoice"), text("Reason"), num("Taxable"), num("GST"), num("Total")), rows,
        row("TOTAL", "", "", "", "", money(taxable), money(gst), money(total)));
    return done(b, all.truncated(), null, "PURCHASE_RETURNS" + dates(from, to));
  }

  /** Suppliers with what is due. */
  public Export suppliers(String q, Boolean active) {
    var all = all(p -> suppliers.list(q, active, p, 50));
    var b = doc("Suppliers", asOn());
    long owed = 0;
    List<List<Object>> rows = new ArrayList<>();
    for (var s : all.items()) {
      owed += s.balancePaise();
      rows.add(row(s.name(), s.phone(), s.gstin(), s.address(), s.purchaseCount(), when(s.lastPurchaseAt()), money(s.advancePaise()), money(s.balancePaise()),
          s.active() ? "" : "Switched off"));
    }
    b.table("", List.of(text("Supplier"), text("Phone"), text("GSTIN"), text("Address"), num("Purchases"), text("Last purchase"), num("Advance"), num("You owe"),
        text("Status")), rows, row("TOTAL", "", "", "", "", "", "", money(owed), ""));
    b.note("You owe below zero: the supplier owes you.");
    return done(b, all.truncated(), q, "SUPPLIERS_" + today());
  }

  /** One supplier's statement with the running balance. */
  public Export supplierStatement(UUID id, LocalDate from, LocalDate to) {
    var first = supplierCredit.statement(id, from, to, 0, 50);
    var all = all(p -> p == 0 ? first.rows() : supplierCredit.statement(id, from, to, p, 50).rows());
    var b = doc("Supplier statement - " + first.supplierName(), periodOrAll(from, to));
    b.facts("", List.of(new Fact("Opening balance", money(first.openingBalancePaise())), new Fact("Closing balance", money(first.closingBalancePaise()))));
    List<List<Object>> rows = new ArrayList<>();
    for (var r : all.items()) {
      rows.add(row(ReportExports.day(r.date()), "PAYMENT".equals(r.kind()) && "CREDIT_NOTE".equalsIgnoreCase(r.mode()) ? "Adjusted with credit note" : entry(r.kind()),
          r.invoiceNo(), r.mode(), r.reference(), money(r.amountPaise()), money(r.balancePaise())));
    }
    b.table("", List.of(text("Date"), text("Entry"), text("Invoice"), text("Mode"), text("Reference"), num("Amount"), num("Balance")), rows,
        row("CLOSING", "", "", "", "", "", money(first.closingBalancePaise())));
    b.note("Above zero: you owe the supplier. Below zero: the supplier owes you.");
    return done(b, all.truncated(), null, "SUPPLIER_STATEMENT_" + file(first.supplierName()) + dates(from, to));
  }

  // ================================================================== customers and orders

  /** Customers found by name, e-mail or mobile. */
  public Export customers(String q) {
    var all = all(p -> customers.search(q, p, 50));
    var b = doc("Customers", asOn());
    List<List<Object>> rows = new ArrayList<>();
    for (var c : all.items()) rows.add(row(c.name(), c.mobile(), c.email(), when(c.createdAt()), c.active() ? "Active" : "Blocked"));
    b.facts("", List.of(new Fact("Customers", rows.size())));
    b.table("", List.of(text("Customer"), text("Mobile"), text("Email"), text("Since"), text("Status")), rows, null);
    return done(b, all.truncated(), q, "CUSTOMERS_" + today());
  }

  /** One customer's online orders and coin history. */
  public Export customerHistory(UUID id) {
    var c = customers.get(id);
    var placed = all(p -> customers.orders(id, p, 50));
    var coins = all(p -> customers.walletLedger(id, p, 50));
    String name = blank(c.name()) ? c.mobile() : c.name();
    var b = doc("Customer history - " + (name == null ? "" : name), asOn());
    b.facts("", List.of(new Fact("Mobile", c.mobile()), new Fact("Email", c.email()), new Fact("Coins", c.coinBalance()),
        new Fact("Credit owed (udhar)", money(c.creditBalancePaise()))));
    b.table("Online orders", orderCols(), orderRows(placed.items()), orderTotal(placed.items()));
    List<List<Object>> rows = new ArrayList<>();
    for (var w : coins.items()) {
      String kind = switch (w.kind()) {
        case "EARN" -> "Earned";
        case "REDEEM" -> "Used";
        case "REVERSE" -> "Returned";
        case "ADJUST" -> "Adjusted by admin";
        case "EXPIRE" -> "Expired";
        default -> w.kind();
      };
      rows.add(row(when(w.createdAt()), kind, w.coins(), when(w.expiresAt())));
    }
    b.table("Coins", List.of(text("Date"), text("Entry"), num("Coins"), text("Valid until")), rows, null);
    b.note("Counter bills and payments are in the customer's account statement (Accounts).");
    return done(b, placed.truncated() || coins.truncated(), null, "CUSTOMER_" + file(name) + "_" + today());
  }

  /** Online orders with the filters of the page. */
  public Export orders(String status, boolean needsAction, String q, String from, String to, String date) {
    var all = all(p -> orders.adminList(new OrderService.AdminQuery(status, needsAction, q, from, to, date), p, 50));
    var b = doc("Orders" + (needsAction ? " that need action" : blank(status) ? "" : " - " + status.replace('_', ' ').toLowerCase(Locale.ROOT)),
        !blank(date) ? ReportExports.day(LocalDate.parse(date.strip())) : blank(from) && blank(to) ? "All dates" : "From " + dayOf(from) + (blank(to) ? "" : " to " + dayOf(to)));
    b.facts("", List.of(new Fact("Orders", all.items().size())));
    b.table("", orderCols(), orderRows(all.items()), orderTotal(all.items()));
    b.note("The total leaves out cancelled orders.");
    return done(b, all.truncated(), q, "ORDERS_" + (blank(date) ? today() : date.strip()));
  }

  private static List<Col> orderCols() {
    return List.of(text("Date"), text("Order"), text("Customer"), text("Mobile"), text("Type"), num("Items"), text("Payment"), text("Paid"), text("Status"),
        num("Discount"), num("Total"));
  }

  private static List<List<Object>> orderRows(List<OrderViews.AdminSummary> found) {
    List<List<Object>> rows = new ArrayList<>();
    for (var o : found) {
      rows.add(row(when(o.placedAt()), o.orderNo(), o.customerName(), o.customerMobile(), o.fulfilment(), o.itemCount(), o.paymentMethod(), o.paymentStatus(),
          o.status().replace('_', ' '), money(o.couponDiscountPaise() + o.coinDiscountPaise()), money(o.totalPaise())));
    }
    return rows;
  }

  private static List<Object> orderTotal(List<OrderViews.AdminSummary> found) {
    long total = 0, off = 0;
    for (var o : found) {
      if ("CANCELLED".equals(o.status())) continue;
      total += o.totalPaise();
      off += o.couponDiscountPaise() + o.coinDiscountPaise();
    }
    return row("TOTAL", "", "", "", "", "", "", "", "", money(off), money(total));
  }

  // ================================================================== stock

  /** Products and packs with price and stock; {@code show} is all, active, low, out or inactive, {@code q} part of the name or category. */
  public Export products(String q, UUID categoryId, String show) {
    String want = blank(show) ? "all" : show.strip().toLowerCase(Locale.ROOT);
    if (!Set.of("all", "active", "low", "out", "inactive").contains(want)) throw ApiException.validation("show", "all, active, low, out or inactive");
    Map<UUID, String> names = new HashMap<>();
    for (AdminCategory c : catalog.adminCategories()) names.put(c.id(), c.nameEn());
    String part = blank(q) ? "" : q.strip().toLowerCase(Locale.ROOT);
    Boolean active = "all".equals(want) ? null : (Boolean) !"inactive".equals(want);
    var all = all(p -> catalog.adminList(null, categoryId, null, active, false, null, p, 50));
    List<AdminProduct> found = all.items().stream().filter(p -> switch (want) {
      case "low" -> p.qtyOnHand() <= p.lowThreshold();
      case "out" -> p.qtyOnHand() <= 0;
      default -> true;
    }).filter(p -> part.isEmpty() || (p.nameEn() + "\n" + p.nameGu() + "\n" + names.getOrDefault(p.categoryId(), "")).toLowerCase(Locale.ROOT).contains(part)).toList();
    Map<UUID, ProductGst> gst = found.isEmpty() ? Map.of() : posCatalog.gstFor(found.stream().map(AdminProduct::id).toList());
    Map<UUID, String> weighed = catalog.weighedUnits(gst.keySet());
    List<List<Object>> rows = new ArrayList<>();
    for (AdminProduct p : found) {
      ProductGst g = gst.getOrDefault(p.id(), ProductGst.UNSET);
      rows.add(row(p.nameEn(), p.packSize(), names.getOrDefault(p.categoryId(), ""), g.hsn(),
          g.gstPercent() == null ? "" : g.gstPercent().stripTrailingZeros().toPlainString() + "%", money(p.mrpPaise()), money(p.pricePaise()), StockQuantity.cell(p.qtyOnHand(), weighed.get(p.id())),
          !p.active() ? "Inactive" : p.qtyOnHand() <= 0 ? "Out of stock" : p.qtyOnHand() <= p.lowThreshold() ? "Low" : ""));
    }
    var b = doc("Inventory" + switch (want) {
      case "active" -> " - active";
      case "low" -> " - low stock";
      case "out" -> " - out of stock";
      case "inactive" -> " - inactive";
      default -> "";
    }, asOn());
    b.facts("", List.of(new Fact("Packs", rows.size())));
    b.table("", List.of(text("Product"), text("Pack"), text("Category"), text("HSN"), num("GST"), num("MRP"), num("Price"), num("Stock"), text("Note")), rows, null);
    b.note("Price and MRP of loose items are for 1 kg (or 1 litre).");
    return done(b, all.truncated(), q, "INVENTORY_" + today());
  }

  // ================================================================== money

  /** Refunds sent back to customers. */
  public Export refunds(String status) {
    var all = all(p -> payments.refunds(status, p, 50));
    var b = doc("Refunds" + (blank(status) ? "" : " - " + status.strip().toLowerCase(Locale.ROOT)), asOn());
    long total = 0;
    List<List<Object>> rows = new ArrayList<>();
    for (var r : all.items()) {
      total += r.amountPaise();
      rows.add(row(when(r.createdAt()), r.reason(), r.status(), r.attempts(), r.lastError(), money(r.amountPaise())));
    }
    b.table("", List.of(text("Date"), text("Reason"), text("Status"), num("Attempts"), text("Last error"), num("Amount")), rows,
        row("TOTAL", "", "", "", "", money(total)));
    return done(b, all.truncated(), null, "REFUNDS_" + today());
  }

  /** Settlements paid out by the payment providers. */
  public Export settlements(LocalDate from, LocalDate to, UUID accountId, String provider, String source) {
    var all = all(p -> bank.settlements(from, to, accountId, provider, source, p, 50));
    var b = doc("Settlements", periodOrLast30(from, to));
    long g = 0, f = 0, t = 0, n = 0;
    List<List<Object>> rows = new ArrayList<>();
    for (var s : all.items()) {
      g += s.grossPaise();
      f += s.feePaise();
      t += s.taxPaise();
      n += s.netPaise();
      rows.add(row(when(s.settledAt()), blank(s.utr()) ? s.providerSettlementId() : s.utr(), s.provider(), s.accountName(), s.status(), s.items(), s.unmatchedItems(),
          money(s.grossPaise()), money(s.feePaise()), money(s.taxPaise()), money(s.netPaise())));
    }
    b.table("", List.of(text("Settled"), text("UTR"), text("Provider"), text("Account"), text("Status"), num("Items"), num("Unmatched"), num("Gross"), num("Fee"),
        num("GST"), num("Net")), rows, row("TOTAL", "", "", "", "", "", "", money(g), money(f), money(t), money(n)));
    return done(b, all.truncated(), null, "SETTLEMENTS" + dates(from, to));
  }

  /** The lines of one settlement. */
  public Export settlementItems(UUID id, boolean unmatchedOnly) {
    var s = bank.settlement(id);
    var all = all(p -> bank.settlementItems(id, unmatchedOnly, p, 50));
    String no = blank(s.utr()) ? s.providerSettlementId() : s.utr();
    var b = doc("Settlement " + no + (unmatchedOnly ? " - unmatched" : ""), when(s.settledAt()));
    b.facts("", List.of(new Fact("Provider", s.provider()), new Fact("Account", s.accountName()), new Fact("Gross", money(s.grossPaise())),
        new Fact("Fee", money(s.feePaise())), new Fact("GST on fee", money(s.taxPaise())), new Fact("Net paid out", money(s.netPaise()))));
    List<List<Object>> rows = new ArrayList<>();
    for (var i : all.items()) {
      rows.add(row(i.kind(), blank(i.providerEntityId()) ? i.reference() : i.providerEntityId(), i.method(), !blank(i.orderNo()) ? i.orderNo() : i.invoiceNo(),
          i.matched() ? "Matched" : "Not matched", money(i.grossPaise()), money(i.feePaise()), money(i.taxPaise()), money(i.netPaise())));
    }
    b.table("Items", List.of(text("Kind"), text("Reference"), text("Method"), text("Order / bill"), text("Match"), num("Gross"), num("Fee"), num("GST"), num("Net")),
        rows, null);
    return done(b, all.truncated(), null, "SETTLEMENT_" + file(no));
  }

  /** Money received and not settled yet. */
  public Export unsettled(boolean overdueOnly) {
    var all = all(p -> bank.unsettled(overdueOnly, p, 50));
    var b = doc("Not settled yet" + (overdueOnly ? " - overdue" : ""), asOn());
    long total = 0;
    List<List<Object>> rows = new ArrayList<>();
    for (var u : all.items()) {
      total += u.row().amountPaise();
      rows.add(row(when(u.row().receivedAt()), u.row().reference(), "ONLINE".equals(u.row().source()) ? "Online order" : "Counter bill", u.row().accountName(),
          when(u.expectedBy()), u.overdue() ? "Overdue" : "", money(u.row().amountPaise())));
    }
    b.table("", List.of(text("Received"), text("Reference"), text("From"), text("Account"), text("Expected by"), text("Status"), num("Amount")), rows,
        row("TOTAL", "", "", "", "", "", money(total)));
    return done(b, all.truncated(), null, "NOT_SETTLED_" + today());
  }

  /** Settlement problems. */
  public Export exceptions(String status, String kind) {
    var all = all(p -> settlements.exceptions(status, kind, p, 50));
    var b = doc("Settlement problems", asOn());
    List<List<Object>> rows = new ArrayList<>();
    for (var x : all.items()) {
      rows.add(row(when(x.createdAt()), x.kind().replace('_', ' '), x.reference(), money(x.expectedPaise()), money(x.actualPaise()), x.status(), x.note(),
          when(x.resolvedAt())));
    }
    b.table("", List.of(text("Date"), text("Problem"), text("Reference"), num("Our amount"), num("Provider amount"), text("Status"), text("Note"), text("Resolved")),
        rows, null);
    return done(b, all.truncated(), null, "SETTLEMENT_PROBLEMS_" + today());
  }

  /** Payments that did not add up. */
  public Export anomalies() {
    var all = all(p -> payments.anomalies(p, 50));
    var b = doc("Payment problems", asOn());
    List<List<Object>> rows = new ArrayList<>();
    for (var x : all.items()) rows.add(row(when(x.createdAt()), x.kind(), x.providerRef(), money(x.expectedPaise()), money(x.receivedPaise())));
    b.table("", List.of(text("Date"), text("Problem"), text("Reference"), num("Expected"), num("Received")), rows, null);
    return done(b, all.truncated(), null, "PAYMENT_PROBLEMS_" + today());
  }

  // ================================================================== offers, messages and staff

  /** The flash sales that started in a period. */
  public Export flashRange(LocalDate from, LocalDate to) {
    var r = flash.range(from, to);
    var b = doc("Flash sales report", ReportExports.period(r.from(), r.to()));
    b.facts("", List.of(new Fact("Sales", r.sales()), new Fact("Units sold", r.unitsSold()), new Fact("Revenue", money(r.revenuePaise())),
        new Fact("Discount given", money(r.discountPaise())), new Fact("Customers", r.customers())));
    List<List<Object>> rows = new ArrayList<>();
    for (var s : r.bySale()) {
      rows.add(row(s.name(), s.status(), when(s.startsAt()), when(s.endsAt()), s.unitsSold(), s.orders(), s.bills(), money(s.discountPaise()), money(s.revenuePaise())));
    }
    b.table("Sales", List.of(text("Sale"), text("Status"), text("From"), text("To"), num("Units"), num("Orders"), num("Bills"), num("Discount"), num("Revenue")), rows,
        row("TOTAL", "", "", "", r.unitsSold(), r.orders(), r.bills(), money(r.discountPaise()), money(r.revenuePaise())));
    b.table("Best items", itemCols(), itemRows(r.bestItems()), null);
    return done(b, false, null, "FLASH_SALES_" + r.from() + "_" + r.to());
  }

  /** One flash sale. */
  public Export flashSale(UUID id) {
    var r = flash.report(id);
    var b = doc("Flash sale - " + r.name(), when(r.startsAt()) + " to " + when(r.endsAt()));
    b.facts("", List.of(new Fact("Status", r.status()), new Fact("Units sold", r.unitsSold()), new Fact("Online orders", r.orders()),
        new Fact("Counter bills", r.bills()), new Fact("Revenue", money(r.revenuePaise())), new Fact("Discount given", money(r.discountPaise())),
        new Fact("Customers", r.customers())));
    b.table("Sold per product", itemCols(), itemRows(r.byItem()), row("TOTAL", r.unitsSold(), "", money(r.discountPaise()), money(r.revenuePaise())));
    List<List<Object>> channels = new ArrayList<>();
    for (var c : r.byChannel()) channels.add(row("POS".equals(c.channel()) ? "Counter" : "Online", c.units(), money(c.discountPaise()), money(c.revenuePaise())));
    b.table("By channel", List.of(text("Channel"), num("Units"), num("Discount"), num("Revenue")), channels, null);
    List<List<Object>> hours = new ArrayList<>();
    for (var h : r.byHour()) hours.add(row(h.hour(), h.units(), money(h.revenuePaise())));
    b.table("By hour", List.of(text("Hour"), num("Units"), num("Revenue")), hours, null);
    return done(b, false, null, "FLASH_SALE_" + file(r.name()));
  }

  private static List<Col> itemCols() { return List.of(text("Product"), num("Units"), num("Most allowed"), num("Discount"), num("Revenue")); }

  private static List<List<Object>> itemRows(List<FlashReportService.ItemLine> items) {
    List<List<Object>> rows = new ArrayList<>();
    for (var i : items) rows.add(row(i.nameEn(), i.units(), i.maxQty(), money(i.discountPaise()), money(i.revenuePaise())));
    return rows;
  }

  /** All coupons. */
  public Export coupons() {
    var b = doc("Coupons", asOn());
    List<List<Object>> rows = new ArrayList<>();
    for (var v : promotions.listWithNames()) {
      var c = v.coupon();
      boolean percent = c.kind().toUpperCase(Locale.ROOT).startsWith("PERCENT");
      rows.add(row(c.code(), percent ? c.value() + "%" : money(c.value()), money(c.minOrderPaise()), c.maxDiscountPaise() == 0 ? null : money(c.maxDiscountPaise()),
          when(c.startAt()), when(c.endAt()), c.usedCount(), c.totalLimit() == 0 ? "No limit" : c.totalLimit(), c.active() ? "Active" : "Off"));
    }
    b.table("", List.of(text("Code"), num("Discount"), num("Smallest order"), num("Most discount"), text("From"), text("To"), num("Used"), num("Limit"), text("Status")),
        rows, null);
    return done(b, false, null, "COUPONS_" + today());
  }

  /** The newest referrals. */
  public Export referrals() {
    var b = doc("Refer and earn", asOn());
    List<List<Object>> rows = new ArrayList<>();
    for (var r : referrals.recent()) {
      rows.add(row(when(r.createdAt()), r.referrer(), r.referee(), r.code(), r.status(), r.referrerCoins(), r.refereeCoins(), when(r.rewardedAt())));
    }
    b.table("", List.of(text("Date"), text("Referred by"), text("New customer"), text("Code"), text("Status"), num("Coins"), num("Coins (new)"), text("Rewarded")),
        rows, null);
    b.note("The newest 200 referrals.");
    return done(b, false, null, "REFERRALS_" + today());
  }

  /** Bills sent on WhatsApp. */
  public Export billMessages(String status) {
    var all = all(p -> bills.list(status, p, 50));
    var b = doc("WhatsApp bills" + (blank(status) ? "" : " - " + status.strip().toLowerCase(Locale.ROOT)), asOn());
    List<List<Object>> rows = new ArrayList<>();
    for (var m : all.items()) {
      rows.add(row(when(m.createdAt()), m.invoiceNo(), m.mobile(), money(m.totalPaise()), m.status(), m.attempts(), when(m.sentAt()), m.error()));
    }
    b.table("", List.of(text("Date"), text("Bill"), text("Mobile"), num("Total"), text("Status"), num("Attempts"), text("Sent"), text("Error")), rows, null);
    return done(b, all.truncated(), null, "WHATSAPP_BILLS_" + today());
  }

  /** One worker's salary: months, salary changes and payments. */
  public Export staffSalary(UUID id) {
    var d = payroll.detail(id);
    var s = d.staff();
    var b = doc("Salary history - " + s.name(), asOn());
    b.facts("", List.of(new Fact("Mobile", s.mobile()), new Fact("Work", s.role()), new Fact("Joined", ReportExports.day(s.joinedOn())),
        new Fact("Left", ReportExports.day(s.leftOn())), new Fact("Salary a month", money(s.monthlySalaryPaise())), new Fact("Salary owed so far", money(s.creditedPaise())),
        new Fact("Paid", money(s.paidPaise())), new Fact(s.payablePaise() < 0 ? "Paid in advance" : "Still to pay", money(Math.abs(s.payablePaise())))));
    List<List<Object>> months = new ArrayList<>();
    for (var m : d.months()) {
      months.add(row(m.month() + (m.credited() ? "" : " (running)"), m.presentDays() + "/" + m.employedDays(), m.absentDays(), m.halfDays(), money(m.earnedPaise()),
          money(m.paidPaise()), money(m.balancePaise())));
    }
    b.table("Month by month", List.of(text("Month"), num("Worked"), num("Absent"), num("Half day"), num("Salary"), num("Paid"), num("Balance")), months, null);
    long paid = 0;
    List<List<Object>> pays = new ArrayList<>();
    for (var p : d.payments()) {
      if (p.voidedAt() == null) paid += p.amountPaise();
      pays.add(row(when(p.paidAt()), p.accountName(), p.reference(), p.note(), p.voidedAt() == null ? "" : "Cancelled", money(p.amountPaise())));
    }
    b.table("Payments", List.of(text("Date"), text("From account"), text("Reference"), text("Note"), text("Status"), num("Amount")), pays,
        row("TOTAL", "", "", "", "", money(paid)));
    List<List<Object>> changes = new ArrayList<>();
    for (var c : d.salaries()) changes.add(row(ReportExports.day(c.effectiveFrom()), money(c.monthlyPaise())));
    b.table("Salary changes", List.of(text("From"), num("Salary a month")), changes, null);
    return done(b, false, null, "SALARY_" + file(s.name()) + "_" + today());
  }

  // ================================================================== helpers

  private ReportDoc.Builder doc(String title, String period) { return ReportDoc.builder(title, shop.get().shopName(), period); }

  private static Export done(ReportDoc.Builder b, boolean truncated, String q, String name) {
    if (truncated) b.note(CUT);
    if (!blank(q)) b.note("Search: " + q.strip());
    return new Export(b.build(), name);
  }

  private LocalDate today() { return LocalDate.ofInstant(clock.instant(), InvoiceNumbers.SHOP_ZONE); }

  private String asOn() { return "As on " + ReportExports.day(today()); }

  private static boolean blank(String s) { return s == null || s.isBlank(); }

  private static String type(String t) { return PartyService.CUSTOMER.equals(t) ? "Customer" : "Supplier"; }

  private static String who(String type) {
    return blank(type) ? "" : PartyService.CUSTOMER.equalsIgnoreCase(type.strip()) ? " - customers" : " - suppliers";
  }

  private static String balance(long paise) {
    return ReportExports.rupees(Math.abs(paise)) + (paise > 0 ? " Dr" : paise < 0 ? " Cr" : "");
  }

  private static String periodOrAll(LocalDate from, LocalDate to) { return from == null && to == null ? "All dates" : ReportExports.period(from, to); }

  private static String periodOrLast30(LocalDate from, LocalDate to) { return from == null && to == null ? "Last 30 days" : ReportExports.period(from, to); }

  private static String dates(LocalDate from, LocalDate to) { return (from == null ? "" : "_" + from) + (to == null || to.equals(from) ? "" : "_" + to); }

  /** The day of a filter that is a date or a point in time. */
  private static String dayOf(String at) {
    try {
      String t = at.strip();
      if (t.length() == 10) return ReportExports.day(LocalDate.parse(t));
      return when(t.endsWith("Z") ? Instant.parse(t) : java.time.LocalDateTime.parse(t).atZone(InvoiceNumbers.SHOP_ZONE).toInstant());
    } catch (java.time.format.DateTimeParseException e) {
      return at.strip();
    }
  }

  /** A name as part of a file name: letters and digits only. */
  private static String file(String name) {
    String s = name == null ? "" : name.replaceAll("[^A-Za-z0-9]+", "_").replaceAll("^_+|_+$", "");
    return s.isEmpty() ? "ACCOUNT" : s.length() > 40 ? s.substring(0, 40) : s;
  }

  private static String entry(String kind) {
    return switch (kind) {
      case "BILL" -> "Sales bill";
      case "SALE" -> "Credit sale";
      case "RETURN" -> "Sales return";
      case "ADVANCE_USED" -> "Advance used";
      case "RETURN_ADVANCE" -> "Return kept as advance";
      case "PURCHASE" -> "Purchase bill";
      case "BILL_PAYMENT" -> "Paid on a purchase bill";
      case "PURCHASE_RETURN" -> "Purchase return";
      case "SUPPLIER_REFUND" -> "Refund received";
      case "CREDIT_USED" -> "Credit used (adjusted)";
      case "RECEIVED" -> "Money received";
      case "PAID_OUT" -> "Money paid";
      case "REVERSAL" -> "Cancelled entry";
      case "PAYMENT", "REPAYMENT" -> "Payment";
      case "OPENING" -> "Opening balance";
      case "ADJUST" -> "Correction";
      default -> kind.charAt(0) + kind.substring(1).toLowerCase(Locale.ROOT).replace('_', ' ');
    };
  }
}
