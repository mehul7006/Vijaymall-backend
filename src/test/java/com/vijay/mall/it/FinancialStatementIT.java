package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** Profit and loss, the stock-method cost check and the balance sheet, from a purchase, a sale, an expense and an asset. */
@SuppressWarnings({"unchecked", "rawtypes"})
class FinancialStatementIT extends IntegrationTestBase {
  private final String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();

  private long n(Object o) { return ((Number) o).longValue(); }

  private String uniq(String p) { return p + " " + UUID.randomUUID().toString().substring(0, 8); }

  private Map report() {
    var r = get("/api/v1/admin/reports/financials?from=" + today + "&to=" + today, adminToken());
    assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
    return r.getBody();
  }

  /** The amount of the first line of a statement whose label starts with {@code label}. */
  private long line(Map statement, String label) {
    for (Map s : (List<Map>) statement.get("sections")) {
      for (Map l : (List<Map>) s.get("lines")) if (((String) l.get("label")).startsWith(label)) return n(l.get("amountPaise"));
    }
    throw new AssertionError("no line " + label + " in " + statement);
  }

  private void expense(String head, long paise, Object account) {
    var h = post("/api/v1/admin/expense-heads", adminToken(), Map.of("name", head));
    assertThat(h.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    var e = post("/api/v1/admin/expenses", adminToken(), Map.of("headId", h.getBody().get("id"), "amountPaise", paise, "moneyAccountId", account));
    assertThat(e.getStatusCode()).as(String.valueOf(e.getBody())).isEqualTo(HttpStatus.CREATED);
  }

  @Test
  void profitBothCostMethodsAndABalancedBalanceSheet() {
    Map before = report();

    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    String p = (String) post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", uniq("Fin Item"), "nameGu", "વસ્તુ",
        "mrpPaise", 3000, "pricePaise", 3000, "unit", "pack", "packSize", "1", "qtyOnHand", 0)).getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, 0, '', now())", p);
    Map<String, Object> item = new HashMap<>(Map.of("productId", p, "qty", 10, "unitCostPaise", 2000, "gstPercent", 0));
    var buy = call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Fin Supplier", "items", List.of(item)),
        UUID.randomUUID().toString());
    assertThat(buy.getStatusCode()).as(String.valueOf(buy.getBody())).isEqualTo(HttpStatus.CREATED);

    String cashier = token("cashier@vijaysupermall.local");
    Map cart = Map.of("items", List.of(Map.of("productId", p, "qty", 3)));
    long total = n(post("/api/v1/pos/quote", cashier, cart).getBody().get("totalPaise"));
    assertThat(call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments", List.of(Map.of("mode", "CASH", "amountPaise", total))),
        UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CREATED);

    var bank = post("/api/v1/admin/money-accounts", adminToken(), Map.of("name", uniq("Fin Bank"), "kind", "BANK")).getBody();
    post("/api/v1/admin/money-accounts/" + bank.get("id") + "/entries", adminToken(), Map.of("direction", "IN", "amountPaise", 100_000, "note", "opening"));
    expense(uniq("Fin Rent"), 500, bank.get("id"));
    expense(uniq("Fin Asset fridge"), 1_000, bank.get("id"));

    Map after = report();
    Map pnlB = (Map) before.get("profitAndLoss"), pnlA = (Map) after.get("profitAndLoss");
    assertThat(line(pnlA, "Sales - store") - line(pnlB, "Sales - store")).isEqualTo(9_000);
    assertThat(line(pnlA, "Less: cost of goods sold") - line(pnlB, "Less: cost of goods sold")).isEqualTo(-6_000);
    assertThat(line(pnlA, "Total expenses") - line(pnlB, "Total expenses")).as("rent only; the asset is not an expense").isEqualTo(-500);
    assertThat(n(after.get("netProfitPaise")) - n(before.get("netProfitPaise"))).isEqualTo(2_500);
    assertThat(n(after.get("netProfitByStockPaise")) - n(before.get("netProfitByStockPaise"))).as("the stock method agrees here").isEqualTo(2_500);

    Map checkA = (Map) after.get("costCheck"), checkB = (Map) before.get("costCheck");
    assertThat(line(checkA, "Add: purchases") - line(checkB, "Add: purchases")).isEqualTo(20_000);
    assertThat(line(checkA, "Less: closing stock") - line(checkB, "Less: closing stock")).isEqualTo(-14_000);

    Map bs = (Map) after.get("balanceSheet");
    assertThat(line(bs, "TOTAL ASSETS")).isEqualTo(line(bs, "TOTAL LIABILITIES AND CAPITAL"));
    assertThat(line(bs, "Fin Asset fridge")).isEqualTo(1_000);

    var xlsx = client().get().uri("/api/v1/admin/reports/financials/excel?from=" + today + "&to=" + today)
        .header("Authorization", "Bearer " + adminToken()).retrieve().toEntity(byte[].class);
    assertThat(xlsx.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(new String(xlsx.getBody(), 0, 2)).isEqualTo("PK");

    assertThat(get("/api/v1/admin/reports/financials?from=" + today + "&to=2000-01-01", adminToken()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get("/api/v1/admin/reports/financials", cashier).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void anUdharSaleAtTheCounterShowsAsDebtorsOnTheBalanceSheet() {
    Map before = (Map) report().get("balanceSheet");
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    String p = (String) post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", uniq("Fin Udhar"), "nameGu", "વસ્તુ",
        "mrpPaise", 5000, "pricePaise", 5000, "unit", "pack", "packSize", "1", "qtyOnHand", 0)).getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, 0, '', now())", p);
    Map<String, Object> item = new HashMap<>(Map.of("productId", p, "qty", 5, "unitCostPaise", 3000, "gstPercent", 0));
    assertThat(call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Fin Supplier", "items", List.of(item)),
        UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String mobile = "96" + String.format("%08d", (long) (Math.random() * 100_000_000L));
    assertThat(call(HttpMethod.PUT, "/api/v1/admin/credit/limit", adminToken(), Map.of("mobile", mobile, "limitPaise", 100_000), null)
        .getStatusCode()).isEqualTo(HttpStatus.OK);
    String cashier = token("cashier@vijaysupermall.local");
    Map cart = Map.of("items", List.of(Map.of("productId", p, "qty", 2)), "customerMobile", mobile);
    var sold = call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments", List.of(Map.of("mode", "CREDIT", "amountPaise", 10_000))),
        UUID.randomUUID().toString());
    assertThat(sold.getStatusCode()).as(String.valueOf(sold.getBody())).isEqualTo(HttpStatus.CREATED);

    Map after = (Map) report().get("balanceSheet");
    assertThat(line(after, "Sundry debtors") - line(before, "Sundry debtors")).isEqualTo(10_000);
    assertThat(line(after, "TOTAL ASSETS")).isEqualTo(line(after, "TOTAL LIABILITIES AND CAPITAL"));
  }
}
