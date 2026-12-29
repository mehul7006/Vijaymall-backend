package com.vijay.mall.report.export;

import com.vijay.mall.common.export.ReportExports;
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

/** Downloads of the admin lists: each takes the filters of its page plus {@code format} (pdf or xlsx). */
@RestController
@RequestMapping("/api/v1/admin")
public class ListExportController {
  private final ListExportService ex;

  /** Creates the controller. */
  public ListExportController(ListExportService ex) { this.ex = ex; }

  private static ResponseEntity<byte[]> send(ReportExportService.Export e, String format) { return ReportExports.download(e.doc(), format, e.baseName()); }

  /** Customer and supplier accounts. */
  @GetMapping("/parties/export")
  public ResponseEntity<byte[]> parties(@RequestParam(required = false) String type, @RequestParam(required = false) String standing,
                                        @RequestParam(required = false) String q, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.parties(type, standing, q), format);
  }

  /** Pending bills. */
  @GetMapping("/parties/pending-bills/export")
  public ResponseEntity<byte[]> pendingBills(@RequestParam(required = false) String type, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.pendingBills(type), format);
  }

  /** Money received from and paid to customers and suppliers. */
  @GetMapping("/parties/daily/export")
  public ResponseEntity<byte[]> daily(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                      @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.daily(from, to), format);
  }

  /** One party's account statement, or with {@code paymentsOnly} its payment history. */
  @GetMapping("/parties/{type:CUSTOMER|SUPPLIER}/{id}/ledger/export")
  public ResponseEntity<byte[]> partyStatement(@PathVariable String type, @PathVariable UUID id,
                                               @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                               @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                               @RequestParam(defaultValue = "false") boolean paymentsOnly, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.partyStatement(type, id, from, to, paymentsOnly), format);
  }

  /** One customer's udhar ledger. */
  @GetMapping("/credit/accounts/{customerId}/ledger/export")
  public ResponseEntity<byte[]> creditLedger(@PathVariable UUID customerId, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.creditLedger(customerId), format);
  }

  /** Purchases. */
  @GetMapping("/purchases/export")
  public ResponseEntity<byte[]> purchases(@RequestParam(required = false) String paymentStatus, @RequestParam(required = false) UUID supplierId,
                                          @RequestParam(required = false) String supplier, @RequestParam(defaultValue = "false") boolean overdue,
                                          @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                          @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                          @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.purchases(paymentStatus, supplierId, supplier, overdue, from, to), format);
  }

  /** Purchase returns. */
  @GetMapping("/purchase-returns/export")
  public ResponseEntity<byte[]> purchaseReturns(@RequestParam(required = false) UUID supplierId,
                                                @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                                @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                                @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.purchaseReturns(supplierId, from, to), format);
  }

  /** Suppliers. */
  @GetMapping("/suppliers/export")
  public ResponseEntity<byte[]> suppliers(@RequestParam(required = false) String q, @RequestParam(required = false) Boolean active,
                                          @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.suppliers(q, active), format);
  }

  /** One supplier's statement. */
  @GetMapping("/suppliers/{id}/statement/export")
  public ResponseEntity<byte[]> supplierStatement(@PathVariable UUID id, @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                                  @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                                  @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.supplierStatement(id, from, to), format);
  }

  /** Customers. */
  @GetMapping("/customers/export")
  public ResponseEntity<byte[]> customers(@RequestParam(required = false) String q, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.customers(q), format);
  }

  /** One customer's online orders and coins. */
  @GetMapping("/customers/{id}/export")
  public ResponseEntity<byte[]> customerHistory(@PathVariable UUID id, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.customerHistory(id), format);
  }

  /** Online orders. */
  @GetMapping("/orders/export")
  public ResponseEntity<byte[]> orders(@RequestParam(required = false) String status, @RequestParam(defaultValue = "false") boolean needsAction,
                                       @RequestParam(required = false) String q, @RequestParam(required = false) String from,
                                       @RequestParam(required = false) String to, @RequestParam(required = false) String date,
                                       @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.orders(status, needsAction, q, from, to, date), format);
  }

  /** Products and packs with price and stock; show is all, active, low, out or inactive. */
  @GetMapping("/products/export")
  public ResponseEntity<byte[]> products(@RequestParam(required = false) String q, @RequestParam(required = false) UUID categoryId,
                                         @RequestParam(required = false) String show, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.products(q, categoryId, show), format);
  }

  /** Refunds to customers. */
  @GetMapping("/refunds/export")
  public ResponseEntity<byte[]> refunds(@RequestParam(required = false) String status, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.refunds(status), format);
  }

  /** Settlements. */
  @GetMapping("/settlements/export")
  public ResponseEntity<byte[]> settlements(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                            @RequestParam(required = false) UUID accountId, @RequestParam(required = false) String provider,
                                            @RequestParam(required = false) String source, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.settlements(from, to, accountId, provider, source), format);
  }

  /** The lines of one settlement. */
  @GetMapping("/settlements/{id}/items/export")
  public ResponseEntity<byte[]> settlementItems(@PathVariable UUID id, @RequestParam(defaultValue = "false") boolean unmatchedOnly,
                                                @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.settlementItems(id, unmatchedOnly), format);
  }

  /** Money not settled yet. */
  @GetMapping("/settlements/unsettled/export")
  public ResponseEntity<byte[]> unsettled(@RequestParam(defaultValue = "false") boolean overdueOnly, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.unsettled(overdueOnly), format);
  }

  /** Settlement problems. */
  @GetMapping("/settlements/exceptions/export")
  public ResponseEntity<byte[]> exceptions(@RequestParam(required = false) String status, @RequestParam(required = false) String kind,
                                           @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.exceptions(status, kind), format);
  }

  /** Payment problems. */
  @GetMapping("/payments/anomalies/export")
  public ResponseEntity<byte[]> anomalies(@RequestParam(defaultValue = "pdf") String format) { return send(ex.anomalies(), format); }

  /** Flash sales of a period. */
  @GetMapping("/flash-sales/report/export")
  public ResponseEntity<byte[]> flashRange(@RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
                                           @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
                                           @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.flashRange(from, to), format);
  }

  /** One flash sale. */
  @GetMapping("/flash-sales/{id}/report/export")
  public ResponseEntity<byte[]> flashSale(@PathVariable UUID id, @RequestParam(defaultValue = "pdf") String format) { return send(ex.flashSale(id), format); }

  /** Coupons. */
  @GetMapping("/coupons/export")
  public ResponseEntity<byte[]> coupons(@RequestParam(defaultValue = "pdf") String format) { return send(ex.coupons(), format); }

  /** Referrals. */
  @GetMapping("/referral/export")
  public ResponseEntity<byte[]> referrals(@RequestParam(defaultValue = "pdf") String format) { return send(ex.referrals(), format); }

  /** WhatsApp bills. */
  @GetMapping("/bill-messages/export")
  public ResponseEntity<byte[]> billMessages(@RequestParam(required = false) String status, @RequestParam(defaultValue = "pdf") String format) {
    return send(ex.billMessages(status), format);
  }

  /** One worker's salary history. */
  @GetMapping("/payroll/staff/{id}/export")
  public ResponseEntity<byte[]> staffSalary(@PathVariable UUID id, @RequestParam(defaultValue = "pdf") String format) { return send(ex.staffSalary(id), format); }
}
