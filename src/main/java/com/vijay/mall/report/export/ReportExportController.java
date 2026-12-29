package com.vijay.mall.report.export;

import com.vijay.mall.common.export.ReportExports;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin only (everything under /admin): every report as a file to download. Each is the report's own address plus {@code /export}, takes
 * the same filters as the report and {@code format} = pdf (default) or xlsx, and holds all the rows (at most 20,000).
 */
@RestController
@RequestMapping("/api/v1/admin")
public class ReportExportController {
  private final ReportExportService ex;

  /** Creates the controller. */
  public ReportExportController(ReportExportService ex) { this.ex = ex; }

  private static ResponseEntity<byte[]> send(ReportExportService.Export e, String format) {
    return ReportExports.download(e.doc(), format, e.baseName());
  }

  /** GST computation of a month (yyyy-MM, blank = last month). */
  @GetMapping("/reports/gst-computation/export")
  public ResponseEntity<byte[]> gst(@RequestParam(required = false) String month, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.gst(month), format);
  }

  /** Profit and loss and balance sheet. */
  @GetMapping("/reports/financials/export")
  public ResponseEntity<byte[]> financials(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                           @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                           @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.financials(from, to), format);
  }

  /** The sales register, every bill. */
  @GetMapping("/reports/sales-register/export")
  public ResponseEntity<byte[]> salesRegister(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                              @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                              @RequestParam(defaultValue = "ALL") String source, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.salesRegister(from, to, source), format);
  }

  /** Item-wise sales. */
  @GetMapping("/reports/item-sales/export")
  public ResponseEntity<byte[]> itemSales(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                          @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                          @RequestParam(defaultValue = "ALL") String source, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.itemSales(from, to, source), format);
  }

  /** The sales summary. */
  @GetMapping("/reports/summary/export")
  public ResponseEntity<byte[]> summary(@RequestParam(required = false) String period,
                                        @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                        @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                        @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.summary(period, from, to), format);
  }

  /** Margin by product, category or day; all rows. */
  @GetMapping("/reports/margin/export")
  public ResponseEntity<byte[]> margin(@RequestParam(defaultValue = "product") String groupBy,
                                       @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                       @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                       @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.margin(groupBy, from, to), format);
  }

  /** Counter controls by cashier. */
  @GetMapping("/reports/counter-controls/export")
  public ResponseEntity<byte[]> counterControls(@RequestParam(required = false) String period,
                                                @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                                @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                                @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.counterControls(period, from, to), format);
  }

  /** The udhar report. */
  @GetMapping("/reports/credit/export")
  public ResponseEntity<byte[]> credit(@RequestParam(required = false) String period,
                                       @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                       @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                       @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.creditReport(period, from, to), format);
  }

  /** Udhar accounts (sundry debtors). */
  @GetMapping("/credit/accounts/export")
  public ResponseEntity<byte[]> creditAccounts(@RequestParam(defaultValue = "true") boolean outstandingOnly,
                                               @RequestParam(defaultValue = "false") boolean eligibleOnly, @RequestParam(required = false) String q,
                                               @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.creditAccounts(outstandingOnly, eligibleOnly, q), format);
  }

  /** Expiry report, day by day. */
  @GetMapping("/reports/expiry/export")
  public ResponseEntity<byte[]> expiry(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                       @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                       @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.expiry(from, to), format);
  }

  /** Stock removed without a sale. */
  @GetMapping("/reports/destroyed/export")
  public ResponseEntity<byte[]> destroyed(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                          @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                          @RequestParam(required = false) String reason, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.destroyed(from, to, reason), format);
  }

  /** Lots expiring within some days. */
  @GetMapping("/stock/expiring/export")
  public ResponseEntity<byte[]> expiring(@RequestParam(required = false) Integer days, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.expiring(days), format);
  }

  /** Stock value at cost; all rows. */
  @GetMapping("/stock/valuation/export")
  public ResponseEntity<byte[]> valuation(@RequestParam(defaultValue = "product") String groupBy, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.valuation(groupBy), format);
  }

  /** Low stock. */
  @GetMapping("/stock/low/export")
  public ResponseEntity<byte[]> low(@RequestParam(defaultValue = "200") int limit, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.lowStock(limit), format);
  }

  /** Stock movements of a period (default the last 30 days) with an item-wise summary. */
  @GetMapping("/stock-movements/export")
  public ResponseEntity<byte[]> stockMovements(@RequestParam(required = false) UUID productId,
                                               @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                               @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                               @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.stockMovements(productId, from, to), format);
  }

  /** Purchase register, line by line; all rows. */
  @GetMapping("/reports/purchases/register/export")
  public ResponseEntity<byte[]> purchaseRegister(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                                 @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                                 @RequestParam(required = false) UUID supplierId, @RequestParam(required = false) UUID productId,
                                                 @RequestParam(required = false) BigDecimal gstRate, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.purchaseRegister(from, to, supplierId, productId, gstRate), format);
  }

  /** Input GST. */
  @GetMapping("/reports/purchases/input-gst/export")
  public ResponseEntity<byte[]> inputGst(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                         @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                         @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.inputGst(from, to), format);
  }

  /** Purchase discounts. */
  @GetMapping("/reports/purchases/discounts/export")
  public ResponseEntity<byte[]> discounts(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                          @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                          @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.purchaseDiscounts(from, to), format);
  }

  /** Supplier dues by age. */
  @GetMapping("/reports/purchases/ageing/export")
  public ResponseEntity<byte[]> ageing(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate asOf,
                                       @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.ageing(asOf), format);
  }

  /** Expenses; all rows. */
  @GetMapping("/expenses/export")
  public ResponseEntity<byte[]> expenses(@RequestParam(required = false) UUID headId, @RequestParam(required = false) UUID moneyAccountId,
                                         @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                         @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                         @RequestParam(defaultValue = "false") boolean includeCancelled,
                                         @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.expenses(headId, moneyAccountId, from, to, includeCancelled), format);
  }

  /** One money account's book. */
  @GetMapping("/money-accounts/{id}/book/export")
  public ResponseEntity<byte[]> book(@PathVariable UUID id, @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                     @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                     @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.accountBook(id, from, to), format);
  }

  /** Receipts by account and method. */
  @GetMapping("/bank-reports/receipts/export")
  public ResponseEntity<byte[]> receipts(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                         @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                         @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.bankReceipts(from, to), format);
  }

  /** Attendance and salary register of a month (yyyy-MM, default this month). */
  @GetMapping("/payroll/register/export")
  public ResponseEntity<byte[]> payroll(@RequestParam(required = false) String month, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.payrollRegister(month), format);
  }

  /** Counter shifts. */
  @GetMapping("/pos/shifts/export")
  public ResponseEntity<byte[]> shifts(@RequestParam(required = false) UUID cashierId, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.shifts(cashierId), format);
  }

  /** The audit log. */
  @GetMapping("/audit-log/export")
  public ResponseEntity<byte[]> auditLog(@RequestParam(required = false) UUID actorId, @RequestParam(required = false) String action,
                                         @RequestParam(required = false) String entity, @RequestParam(required = false) String entityId,
                                         @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                         @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                         @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.auditLog(actorId, action, entity, entityId, from, to), format);
  }
}
