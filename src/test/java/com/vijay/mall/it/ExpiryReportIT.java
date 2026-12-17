package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** The expiry report: day-wise stock on the shelf, sold stock removed, purchase details shown. */
class ExpiryReportIT extends IntegrationTestBase {
  private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));

  private String product(String name) {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    String id = (String) post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", name, "nameGu", "વસ્તુ",
        "mrpPaise", 5000, "pricePaise", 5000, "unit", "pack", "packSize", "1 kg", "qtyOnHand", 0)).getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, 5, '', now())", id);
    return id;
  }

  private void buy(String product, int qty, LocalDate expiry, String invoice) {
    var r = call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Expiry Traders", "invoiceNo", invoice,
        "invoiceDate", today.minusDays(2).toString(), "items", List.of(Map.of("productId", product, "qty", qty, "unitCostPaise", 4000,
            "gstPercent", 5, "batchNo", "B-" + invoice, "expiryDate", expiry.toString()))), UUID.randomUUID().toString());
    assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
  }

  private void sell(String product, int qty) {
    String cashier = token("cashier@vijaysupermall.local");
    Map cart = Map.of("items", List.of(Map.of("productId", product, "qty", qty)));
    long total = ((Number) post("/api/v1/pos/quote", cashier, cart).getBody().get("totalPaise")).longValue();
    var s = call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments", List.of(Map.of("mode", "CASH", "amountPaise", total))),
        UUID.randomUUID().toString());
    assertThat(s.getStatusCode()).as(String.valueOf(s.getBody())).isEqualTo(HttpStatus.CREATED);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> report(LocalDate from, LocalDate to) {
    return (Map<String, Object>) get("/api/v1/admin/reports/expiry?from=" + from + "&to=" + to, adminToken()).getBody();
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> lotsOf(Map<String, Object> report, String name) {
    return ((List<Map<String, Object>>) report.get("days")).stream()
        .flatMap(d -> ((List<Map<String, Object>>) d.get("items")).stream().map(l -> {
          Map<String, Object> m = new java.util.HashMap<>(l);
          m.put("day", d.get("date"));
          m.put("daysLeft", d.get("daysLeft"));
          return m;
        }))
        .filter(l -> name.equals(l.get("name"))).toList();
  }

  @Test
  void showsWhatIsLeftDayByDayAndDropsSoldStock() {
    String tag = UUID.randomUUID().toString().substring(0, 6);
    String milk = "Milk " + tag, curd = "Curd " + tag;
    String a = product(milk), b = product(curd);
    buy(a, 10, today.plusDays(3), "INV-" + tag + "-1");
    buy(b, 4, today.plusDays(10), "INV-" + tag + "-2");

    Map<String, Object> week = report(today, today.plusDays(7));
    var milkLots = lotsOf(week, milk);
    assertThat(milkLots).singleElement().satisfies(l -> {
      assertThat(l).containsEntry("qty", 10).containsEntry("day", today.plusDays(3).toString()).containsEntry("daysLeft", 3)
          .containsEntry("supplierName", "Expiry Traders").containsEntry("invoiceNo", "INV-" + tag + "-1")
          .containsEntry("purchaseDate", today.minusDays(2).toString()).containsEntry("valuePaise", 40000);
    });
    assertThat(lotsOf(week, curd)).isEmpty(); // expires after the range

    sell(a, 6); // part sold: 4 left
    assertThat(lotsOf(report(today, today.plusDays(7)), milk))
        .singleElement().satisfies(l -> assertThat(l).containsEntry("qty", 4));

    // one particular day
    Map<String, Object> day = report(today.plusDays(10), today.plusDays(10));
    assertThat(lotsOf(day, curd)).singleElement().satisfies(l -> assertThat(l).containsEntry("qty", 4));

    sell(b, 4); // all sold: gone from the list
    assertThat(lotsOf(report(today.plusDays(10), today.plusDays(10)), curd))
        .isEmpty();

    assertThat(get("/api/v1/admin/reports/expiry?from=" + today + "&to=" + today.minusDays(1), adminToken()).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get("/api/v1/admin/reports/expiry", token("cashier@vijaysupermall.local")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }
}
