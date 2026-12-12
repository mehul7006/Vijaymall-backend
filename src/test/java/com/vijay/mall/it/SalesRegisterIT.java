package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** Sales register and item-wise sales against real PostgreSQL: a counter bill with GST, a FIFO cost, a return and the payments. */
@SuppressWarnings({"unchecked", "rawtypes"})
class SalesRegisterIT extends IntegrationTestBase {
  private static final String R = "/api/v1/admin/reports";
  private static final long COST = 12_000; // ₹120 a piece

  @AfterEach
  void tidy() { jdbc.update("update product set active = false where name_en like 'Register Item %'"); }

  private static long n(Object o) { return ((Number) o).longValue(); }

  private String product() {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    var res = post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", "Register Item " + UUID.randomUUID(),
        "nameGu", "વસ્તુ", "mrpPaise", 20000, "pricePaise", 18000, "unit", "pack", "packSize", "1 kg", "qtyOnHand", 0));
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String id = (String) res.getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, 5, '1006', now())", id);
    Map<String, Object> item = new HashMap<>(Map.of("productId", id, "qty", 10, "unitCostPaise", COST));
    var bought = call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Register Supplier", "items", List.of(item)),
        UUID.randomUUID().toString());
    assertThat(bought.getStatusCode()).as(String.valueOf(bought.getBody())).isEqualTo(HttpStatus.CREATED);
    return id;
  }

  @Test
  void billShowsSaleWithoutGstCostPaymentsAndProfitAfterAReturn() {
    String admin = adminToken();
    String cashier = token("cashier@vijaysupermall.local");
    String product = product();

    // 3 pieces at the counter, paid ₹100 by UPI and the rest in cash
    Map cart = Map.of("items", List.of(Map.of("productId", product, "qty", 3)));
    long total = n(post("/api/v1/pos/quote", cashier, cart).getBody().get("totalPaise"));
    var sold = call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments",
        List.of(Map.of("mode", "UPI", "amountPaise", 10_000), Map.of("mode", "CASH", "amountPaise", total - 10_000))), UUID.randomUUID().toString());
    assertThat(sold.getStatusCode()).as(String.valueOf(sold.getBody())).isEqualTo(HttpStatus.CREATED);
    String saleId = sold.getBody().get("id").toString();
    String itemId = jdbc.queryForObject("select id::text from pos_sale_item where sale_id = ?::uuid", String.class, saleId);

    // one piece comes back
    var ret = call(HttpMethod.POST, "/api/v1/pos/sales/" + saleId + "/returns", cashier,
        Map.of("items", List.of(Map.of("saleItemId", itemId, "qty", 1)), "reason", "test"), UUID.randomUUID().toString());
    assertThat(ret.getStatusCode()).as(String.valueOf(ret.getBody())).isEqualTo(HttpStatus.CREATED);
    long refund = n(ret.getBody().get("refundPaise"));
    long gst = jdbc.queryForObject("select s.cgst_paise + s.sgst_paise - (select coalesce(sum(cgst_paise + sgst_paise), 0) from pos_return "
        + "where sale_id = s.id) from pos_sale s where s.id = ?::uuid", Long.class, saleId);
    assertThat(gst).as("5% GST on the bill").isPositive();

    long bill = total - refund;
    long sale = bill - gst;
    long cost = 2 * COST;
    String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();

    // the register: this bill with its numbers
    Map reg = get(R + "/sales-register?from=" + today + "&to=" + today + "&source=POS&size=500", admin).getBody();
    Map row = ((List<Map>) reg.get("bills")).stream().filter(b -> saleId.equals(b.get("id"))).findFirst().orElseThrow();
    assertThat(n(row.get("billPaise"))).isEqualTo(bill);
    assertThat(n(row.get("returnedPaise"))).isEqualTo(refund);
    assertThat(n(row.get("gstPaise"))).isEqualTo(gst);
    assertThat(n(row.get("salePaise"))).isEqualTo(sale);
    assertThat(n(row.get("costPaise"))).isEqualTo(cost);
    assertThat(row).containsEntry("costComplete", true).containsEntry("source", "POS");
    assertThat(n(row.get("profitPaise"))).isEqualTo(sale - cost);
    assertThat(((Number) row.get("profitPercent")).doubleValue()).isEqualTo(Math.round((sale - cost) * 1000.0 / sale) / 10.0);
    List<Map> pays = (List<Map>) row.get("payments");
    assertThat(pays).anySatisfy(p -> assertThat(p).containsEntry("mode", "UPI").containsEntry("amountPaise", 10_000));
    assertThat(pays).anySatisfy(p -> assertThat(p).containsEntry("mode", "CASH"));
    Map totals = (Map) reg.get("totals");
    assertThat(n(totals.get("bills"))).isGreaterThanOrEqualTo(1);
    assertThat((List<Map>) totals.get("byMode")).anySatisfy(p -> assertThat(p).containsEntry("mode", "UPI"));

    // the bill item by item
    Map detail = get(R + "/sales-register/POS/" + saleId, admin).getBody();
    List<Map> lines = (List<Map>) detail.get("lines");
    assertThat(lines).hasSize(1);
    assertThat(lines.getFirst()).containsEntry("qty", 2).containsEntry("returnedQty", 1).containsEntry("costPaise", (int) cost);
    assertThat(n(lines.getFirst().get("gstPaise")) + n(lines.getFirst().get("salePaise"))).isEqualTo(n(lines.getFirst().get("valuePaise")));

    // the same sale product by product, and the bills of the product
    Map items = get(R + "/item-sales?from=" + today + "&to=" + today + "&source=POS", admin).getBody();
    Map it = ((List<Map>) items.get("items")).stream().filter(x -> product.equals(x.get("productId"))).findFirst().orElseThrow();
    assertThat(n(it.get("qty"))).isEqualTo(2);
    assertThat(n(it.get("bills"))).isEqualTo(1);
    assertThat(n(it.get("costPaise"))).isEqualTo(cost);
    assertThat(it).containsEntry("costComplete", true);
    Map ib = get(R + "/item-sales/" + product + "?from=" + today + "&to=" + today, admin).getBody();
    assertThat((List<Map>) ib.get("bills")).singleElement().satisfies(b -> assertThat(b).containsEntry("billId", saleId));
  }

  @Test
  void badRangesAndSourcesAreRefused() {
    String admin = adminToken();
    assertThat(get(R + "/sales-register?from=2026-05-10&to=2026-05-01", admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get(R + "/sales-register?from=2024-01-01&to=2026-01-01", admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get(R + "/item-sales?source=SHOP", admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get(R + "/sales-register/POS/" + UUID.randomUUID(), admin).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    // cashiers may not read profit
    assertThat(get(R + "/sales-register", token("cashier@vijaysupermall.local")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }
}
