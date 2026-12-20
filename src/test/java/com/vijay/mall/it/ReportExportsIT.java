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
    assertThat(moves).contains("Item-wise summary", name, "Purchased in", "Sold out", "Counter sale", "Purchase");
    String register = text(download(A + "/reports/sales-register/export?" + d, admin).getBody());
    assertThat(register).contains("Sales register", (String) sale.getBody().get("invoiceNo"));

    // pdf is the default format; a wrong format or range is a 400
    assertThat(new String(download(A + "/stock/low/export", admin).getBody(), 0, 5)).isEqualTo("%PDF-");
    assertThat(download(A + "/stock/low/export?format=doc", admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(download(A + "/stock-movements/export?from=" + today + "&to=" + today.minusDays(1), admin).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
  }
}
