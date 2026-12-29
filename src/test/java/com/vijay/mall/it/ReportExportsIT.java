package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Every report downloads as a PDF and as an Excel file, admin only. */
class ReportExportsIT extends IntegrationTestBase {
  private static final String A = "/api/v1/admin";
  private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));

  private ResponseEntity<byte[]> download(String url, String token) {
    return client().get().uri(url).header("Authorization", "Bearer " + token)
        .exchange((req, res) -> ResponseEntity.status(res.getStatusCode()).headers(res.getHeaders()).body(res.getBody().readAllBytes()));
  }

  private static String text(byte[] pdf) throws Exception {
    try (var doc = Loader.loadPDF(pdf)) {
      return new PDFTextStripper().getText(doc);
    }
  }

  @Test
  void everyReportDownloadsAsPdfAndExcel() throws Exception {
    String admin = adminToken();
    String cashier = token("cashier@vijaysupermall.local");
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    String name = "Export Item " + UUID.randomUUID().toString().substring(0, 8);
    String p = (String) post(A + "/products", admin, Map.of("categoryId", category, "nameEn", name, "nameGu", "વસ્તુ", "mrpPaise", 5000,
        "pricePaise", 5000, "unit", "pack", "packSize", "1", "qtyOnHand", 0)).getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, 0, '', now())", p);
    var buy = call(HttpMethod.POST, A + "/purchases", admin, Map.of("supplierName", "Export Supplier", "invoiceNo", "EXP-1",
        "items", List.of(new HashMap<>(Map.of("productId", p, "qty", 20, "unitCostPaise", 3000, "gstPercent", 0)))), UUID.randomUUID().toString());
    assertThat(buy.getStatusCode()).as(String.valueOf(buy.getBody())).isEqualTo(HttpStatus.CREATED);
    var sale = call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", Map.of("items", List.of(Map.of("productId", p, "qty", 3))),
        "payments", List.of(Map.of("mode", "CASH", "amountPaise", 15_000))), UUID.randomUUID().toString());
    assertThat(sale.getStatusCode()).as(String.valueOf(sale.getBody())).isEqualTo(HttpStatus.CREATED);
    String account = jdbc.queryForObject("select id::text from money_account limit 1", String.class);

    String d = "from=" + today + "&to=" + today;
    List<String> urls = List.of(
        A + "/reports/gst-computation/export?month=" + YearMonth.from(today),
        A + "/reports/financials/export?" + d,
        A + "/reports/sales-register/export?" + d + "&source=ALL",
        A + "/reports/item-sales/export?" + d,
        A + "/reports/summary/export?" + d,
        A + "/reports/margin/export?groupBy=category&" + d,
        A + "/reports/margin/export?groupBy=day",
        A + "/reports/counter-controls/export?" + d,
        A + "/reports/credit/export?" + d,
        A + "/credit/accounts/export?outstandingOnly=false",
        A + "/reports/expiry/export",
        A + "/reports/destroyed/export?" + d,
        A + "/reports/destroyed/export?reason=DAMAGED",
        A + "/stock/expiring/export?days=30",
        A + "/stock/valuation/export?groupBy=product",
        A + "/stock/low/export",
        A + "/stock-movements/export?" + d,
        A + "/stock-movements/export?productId=" + p,
        A + "/reports/purchases/register/export?" + d,
        A + "/reports/purchases/input-gst/export?" + d,
        A + "/reports/purchases/discounts/export?" + d,
        A + "/reports/purchases/ageing/export",
        A + "/expenses/export?" + d,
        A + "/money-accounts/" + account + "/book/export?" + d,
        A + "/bank-reports/receipts/export?" + d,
        A + "/payroll/register/export?month=" + YearMonth.from(today),
        A + "/pos/shifts/export",
        A + "/audit-log/export?" + d,
        A + "/reports/day-book/export?" + d);
    for (String u : urls) {
      var pdf = download(u + (u.contains("?") ? "&" : "?") + "format=pdf", admin);
      assertThat(pdf.getStatusCode()).as(u + " pdf: " + (pdf.getBody() == null ? "" : new String(pdf.getBody()))).isEqualTo(HttpStatus.OK);
      assertThat(new String(pdf.getBody(), 0, 5)).as(u).isEqualTo("%PDF-");
      assertThat(pdf.getHeaders().getFirst("Content-Disposition")).as(u).contains(".pdf");
      var xlsx = download(u + (u.contains("?") ? "&" : "?") + "format=xlsx", admin);
      assertThat(xlsx.getStatusCode()).as(u + " xlsx: " + (xlsx.getBody() == null ? "" : new String(xlsx.getBody()))).isEqualTo(HttpStatus.OK);
      assertThat(new String(xlsx.getBody(), 0, 2)).as(u).isEqualTo("PK");
      assertThat(xlsx.getHeaders().getFirst("Content-Disposition")).as(u).contains(".xlsx");
      assertThat(download(u, cashier).getStatusCode()).as(u + " cashier").isEqualTo(HttpStatus.FORBIDDEN);
    }

    // the content follows the report: the stock movement has the item-wise summary, the sales register the bill
    String moves = text(download(A + "/stock-movements/export?" + d, admin).getBody());
    assertThat(moves).contains("Item-wise summary", name, "Purchased in", "Sold out", "Destroyed", "Counter sale", "Purchase");
    String register = text(download(A + "/reports/sales-register/export?" + d, admin).getBody());
    assertThat(register).contains("Sales register", (String) sale.getBody().get("invoiceNo"));

    // pdf is the default format; a wrong format or range is a 400
    assertThat(new String(download(A + "/stock/low/export", admin).getBody(), 0, 5)).isEqualTo("%PDF-");
    assertThat(download(A + "/stock/low/export?format=doc", admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(download(A + "/stock-movements/export?from=" + today + "&to=" + today.minusDays(1), admin).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
  }

  /** The first sheet's cells of an Excel file as text. */
  private static String cells(byte[] xlsx) throws Exception {
    StringBuilder out = new StringBuilder();
    try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(xlsx))) {
      for (var e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
        if (e.getName().endsWith(".xml")) out.append(new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
      }
    }
    return out.toString();
  }

  private void both(String url, String token) {
    String u = url + (url.contains("?") ? "&" : "?") + "format=";
    var pdf = download(u + "pdf", token);
    assertThat(pdf.getStatusCode()).as(u + "pdf: " + new String(pdf.getBody())).isEqualTo(HttpStatus.OK);
    assertThat(new String(pdf.getBody(), 0, 5)).as(u).isEqualTo("%PDF-");
    var xlsx = download(u + "xlsx", token);
    assertThat(xlsx.getStatusCode()).as(u + "xlsx: " + new String(xlsx.getBody())).isEqualTo(HttpStatus.OK);
    assertThat(new String(xlsx.getBody(), 0, 2)).as(u).isEqualTo("PK");
  }

  @Test
  void accountsAndListsDownloadWithTheirFilters() throws Exception {
    String admin = adminToken();
    String cashier = token("cashier@vijaysupermall.local");
    String mark = UUID.randomUUID().toString().substring(0, 8);
    String mobile = "9" + String.format("%09d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 1_000_000_000L));
    var made = call(HttpMethod.POST, A + "/parties/CUSTOMER", admin, Map.of("name", "Buyer " + mark, "mobile", mobile, "openingPaise", 50_000,
        "openingSide", "DEBTOR"), UUID.randomUUID().toString());
    assertThat(made.getStatusCode()).as(String.valueOf(made.getBody())).isEqualTo(HttpStatus.CREATED);
    String customer = (String) made.getBody().get("id");
    var seller = call(HttpMethod.POST, A + "/parties/SUPPLIER", admin, Map.of("name", "Seller " + mark, "mobile", mobile, "address", "Main road",
        "unregistered", true, "stateCode", "24", "openingPaise", 90_000, "openingSide", "CREDITOR"), UUID.randomUUID().toString());
    assertThat(seller.getStatusCode()).as(String.valueOf(seller.getBody())).isEqualTo(HttpStatus.CREATED);
    String supplier = (String) seller.getBody().get("id");
    var got = call(HttpMethod.POST, A + "/parties/vouchers", admin, Map.of("partyType", "CUSTOMER", "partyId", customer, "direction", "IN",
        "amountPaise", 12_345, "mode", "CASH", "note", "part " + mark), UUID.randomUUID().toString());
    assertThat(got.getStatusCode()).as(String.valueOf(got.getBody())).isEqualTo(HttpStatus.CREATED);
    var paid = call(HttpMethod.POST, A + "/parties/vouchers", admin, Map.of("partyType", "SUPPLIER", "partyId", supplier, "direction", "OUT",
        "amountPaise", 23_456, "mode", "CASH"), UUID.randomUUID().toString());
    assertThat(paid.getStatusCode()).as(String.valueOf(paid.getBody())).isEqualTo(HttpStatus.CREATED);

    // the statement has the opening balance and the payment; the payment history only the payment
    String d = "from=" + today + "&to=" + today;
    String one = A + "/parties/CUSTOMER/" + customer + "/ledger/export?" + d;
    String full = text(download(one, admin).getBody());
    assertThat(full).contains("Account statement", "Buyer " + mark, "Opening balance", "Money received", "123.45", "376.55 Dr");
    String only = text(download(one + "&paymentsOnly=true", admin).getBody());
    assertThat(only).contains("Payment history", "Money received", "123.45").doesNotContain("Opening balance", "500.00");
    assertThat(cells(download(one + "&format=xlsx", admin).getBody())).contains("Buyer " + mark, "Money received");
    String sup = text(download(A + "/parties/SUPPLIER/" + supplier + "/ledger/export?" + d + "&paymentsOnly=true", admin).getBody());
    assertThat(sup).contains("Seller " + mark, "Money paid", "234.56");

    // the list downloads follow the filters
    String debtors = text(download(A + "/parties/export?standing=DEBTOR&q=" + mark, admin).getBody());
    assertThat(debtors).contains("Buyer " + mark, "376.55").doesNotContain("Seller " + mark);
    assertThat(text(download(A + "/parties/export?type=SUPPLIER&q=" + mark, admin).getBody())).contains("Seller " + mark).doesNotContain("Buyer " + mark);
    assertThat(text(download(A + "/parties/daily/export?" + d, admin).getBody())).contains("Buyer " + mark, "Seller " + mark);
    assertThat(text(download(A + "/customers/export?q=" + mark, admin).getBody())).contains("Buyer " + mark, mobile);
    assertThat(text(download(A + "/suppliers/export?q=" + mark, admin).getBody())).contains("Seller " + mark);

    String staff = (String) post(A + "/payroll/staff", admin, Map.of("name", "Worker " + mark, "mobile", mobile, "role", "Helper", "joinedOn",
        today.toString(), "monthlySalaryPaise", 1_000_000, "note", "")).getBody().get("staff").toString().replaceAll(".*id=([0-9a-f-]{36}).*", "$1");
    assertThat(text(download(A + "/payroll/staff/" + staff + "/export", admin).getBody())).contains("Worker " + mark, "10,000.00");

    // what a cashier may see on the page they may download, the rest not
    for (String u : List.of(one, A + "/parties/export", A + "/parties/pending-bills/export", A + "/parties/daily/export", A + "/purchases/export",
        A + "/purchases/export?overdue=true&supplier=x", A + "/purchase-returns/export", A + "/suppliers/export?active=true",
        A + "/suppliers/" + supplier + "/statement/export", A + "/orders/export", A + "/orders/export?needsAction=true", A + "/orders/export?status=PLACED",
        A + "/orders/export?date=" + today, A + "/orders/export?from=" + today + "T01:30:00", A + "/products/export", A + "/products/export?show=low",
        A + "/products/export?show=out&q=a", A + "/products/export?show=inactive")) {
      both(u, admin);
      assertThat(download(u, cashier).getStatusCode()).as(u + " cashier").isEqualTo(HttpStatus.OK);
    }
    for (String u : List.of(A + "/customers/export", A + "/customers/" + customer + "/export", A + "/credit/accounts/" + customer + "/ledger/export",
        A + "/refunds/export", A + "/refunds/export?status=FAILED", A + "/settlements/export", A + "/settlements/unsettled/export?overdueOnly=true",
        A + "/settlements/exceptions/export?status=OPEN", A + "/payments/anomalies/export", A + "/flash-sales/report/export", A + "/coupons/export",
        A + "/referral/export", A + "/bill-messages/export", A + "/payroll/staff/" + staff + "/export")) {
      both(u, admin);
      assertThat(download(u, cashier).getStatusCode()).as(u + " cashier").isEqualTo(HttpStatus.FORBIDDEN);
    }
    assertThat(download(A + "/products/export?show=wrong", admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }
}
