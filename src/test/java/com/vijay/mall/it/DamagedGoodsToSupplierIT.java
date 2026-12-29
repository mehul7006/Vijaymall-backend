package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Damaged goods: the loss at purchase cost, and what changes when they go back to the supplier. Against real PostgreSQL. */
@SuppressWarnings({"unchecked", "rawtypes"})
class DamagedGoodsToSupplierIT extends IntegrationTestBase {
  private static final String P = "/api/v1/admin/purchases";

  private static long n(Object o) { return ((Number) o).longValue(); }

  private ResponseEntity<Map> send(String path, Object body) { return call(HttpMethod.POST, path, adminToken(), body, UUID.randomUUID().toString()); }

  private String product(int stock) {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    return (String) post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", "Damaged Item " + UUID.randomUUID(), "nameGu", "Item",
        "mrpPaise", 20000, "pricePaise", 15000, "unit", "pack", "packSize", "1", "qtyOnHand", stock)).getBody().get("id");
  }

  /** Ten units at Rs 100; {@code supplierId} null makes a new supplier. */
  private Map buy(String product, Object supplierId, boolean paid) {
    Map<String, Object> b = new HashMap<>(Map.of("gstMode", "NONE", "items",
        List.of(Map.of("productId", product, "qty", 10, "unitCostPaise", 10000, "sellingPricePaise", 15000, "mrpPaise", 20000))));
    if (supplierId == null) b.put("supplierName", "Damaged Supplier " + UUID.randomUUID().toString().substring(0, 6));
    else b.put("supplierId", supplierId);
    if (paid) b.putAll(Map.of("paymentStatus", "PAID", "paymentMode", "CASH"));
    var r = send(P, b);
    assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
    return r.getBody();
  }

  private long due(Map purchase) { return n(get(P + "/" + purchase.get("id"), adminToken()).getBody().get("duePaise")); }

  private long[] profit() {
    Map r = get("/api/v1/admin/reports/financials", adminToken()).getBody();
    return new long[] {n(r.get("netProfitPaise")), n(r.get("netProfitByStockPaise"))};
  }

  private void profitChanged(long[] before, long by) {
    long[] now = profit();
    assertThat(now[0] - before[0]).as("net profit").isEqualTo(by);
    assertThat(now[1] - before[1]).as("net profit by the stock method").isEqualTo(by);
  }

  private String remove(String product, int qty) {
    String lot = jdbc.queryForObject("select id::text from stock_lot where product_id = ?::uuid and qty_remaining > 0", String.class, product);
    var r = send("/api/v1/admin/stock/lots/" + lot + "/remove", Map.of("qty", qty, "reason", "DAMAGED"));
    assertThat(r.getStatusCode().is2xxSuccessful()).as(String.valueOf(r.getBody())).isTrue();
    return (String) r.getBody().get("id");
  }

  private int stock(String product) {
    int lots = jdbc.queryForObject("select sum(qty_remaining) from stock_lot where product_id = ?::uuid", Integer.class, product);
    assertThat(jdbc.queryForObject("select sum(qty_on_hand) from inventory where product_id = ?::uuid", Integer.class, product)).isEqualTo(lots);
    return lots;
  }

  @Test
  void removedStockIsALossUntilItGoesBackToTheSupplier() {
    String p = product(0);
    Map bill = buy(p, null, false);
    long[] before = profit();
    String removal = remove(p, 4);
    profitChanged(before, -40000);

    String path = "/api/v1/admin/stock/removals/" + removal + "/supplier-return", key = UUID.randomUUID().toString();
    var note = call(HttpMethod.POST, path, adminToken(), Map.of("qty", 3), key);
    assertThat(note.getStatusCode()).as(String.valueOf(note.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(n(note.getBody().get("dueReducedPaise"))).isEqualTo(30000);
    assertThat(call(HttpMethod.POST, path, adminToken(), Map.of("qty", 3), key).getBody().get("id")).as("a repeat makes no second note").isEqualTo(note.getBody().get("id"));
    assertThat(due(bill)).isEqualTo(70000);
    assertThat(stock(p)).as("the good stock stays").isEqualTo(6);
    profitChanged(before, -10000);

    Map row = ((List<Map>) get("/api/v1/admin/reports/destroyed", adminToken()).getBody().get("items")).stream().filter(r -> removal.equals(r.get("id"))).findFirst().orElseThrow();
    assertThat(n(row.get("returnedQty"))).isEqualTo(3);
    assertThat(row.get("supplierNote")).isEqualTo(note.getBody().get("noteNo"));

    assertThat(send(path, Map.of("qty", 2)).getStatusCode()).as("only one is left of it").isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(send(path, Map.of("qty", 1)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    profitChanged(before, 0);
  }

  @Test
  void stockWithoutAPurchaseBillCannotGoBack() {
    String p = product(5);
    var r = send("/api/v1/admin/stock/removals/" + remove(p, 1) + "/supplier-return", Map.of("qty", 1));
    assertThat(r.getStatusCode().value()).isEqualTo(422);
    assertThat(r.getBody()).containsEntry("code", "NO_PURCHASE_BILL");
  }

  @Test
  void aReturnOnAPaidBillComesOffTheOldestUnpaidBillAndTheRestIsKept() {
    Map paid = buy(product(0), null, true);
    Object supplier = paid.get("supplierId");
    Map unpaid = buy(product(0), supplier, false);
    Object line = ((List<Map>) paid.get("items")).getFirst().get("id");
    String returns = P + "/" + paid.get("id") + "/returns";
    var first = send(returns, Map.of("items", List.of(Map.of("purchaseItemId", line, "qty", 3)), "reason", "damaged"));
    assertThat(n(first.getBody().get("adjustedPaise"))).isEqualTo(30000);
    assertThat(n(first.getBody().get("creditKeptPaise"))).isZero();
    assertThat(due(unpaid)).isEqualTo(70000);

    // money for the other bill, then a return bigger than what is still due: the rest waits for the next bill
    assertThat(send(P + "/" + unpaid.get("id") + "/payments", Map.of("amountPaise", 50000, "mode", "CASH")).getStatusCode().is2xxSuccessful()).isTrue();
    var second = send(returns, Map.of("items", List.of(Map.of("purchaseItemId", line, "qty", 5)), "reason", "damaged"));
    assertThat(n(second.getBody().get("adjustedPaise"))).isEqualTo(20000);
    assertThat(n(second.getBody().get("creditKeptPaise"))).isEqualTo(30000);
    assertThat(due(unpaid)).isZero();
    assertThat(n(get("/api/v1/admin/suppliers/" + supplier, adminToken()).getBody().get("creditPaise"))).isEqualTo(30000);
  }

  private Map customerBringsBackDamaged(String product, int qty) {
    String cashier = token("cashier@vijaysupermall.local");
    post("/api/v1/pos/shifts/open", cashier, Map.of("openingFloatPaise", 0));
    Map cart = Map.of("items", List.of(Map.of("productId", product, "qty", qty)));
    long total = n(post("/api/v1/pos/quote", cashier, cart).getBody().get("totalPaise"));
    var sale = call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments", List.of(Map.of("mode", "CASH", "amountPaise", total))), UUID.randomUUID().toString());
    assertThat(sale.getStatusCode().is2xxSuccessful()).as(String.valueOf(sale.getBody())).isTrue();
    Object item = ((List<Map>) sale.getBody().get("items")).getFirst().get("id");
    var back = call(HttpMethod.POST, "/api/v1/pos/sales/" + sale.getBody().get("id") + "/returns", cashier, Map.of("items",
        List.of(Map.of("saleItemId", item, "qty", qty, "restock", false)), "reason", "broken", "refunds", List.of(Map.of("mode", "CASH", "amountPaise", total))), UUID.randomUUID().toString());
    assertThat(back.getStatusCode().is2xxSuccessful()).as(String.valueOf(back.getBody())).isTrue();
    Map row = ((List<Map>) get("/api/v1/pos/stock/defective?productId=" + product, adminToken()).getBody().get("items")).getFirst();
    post("/api/v1/pos/stock/defective/" + row.get("id") + "/review", adminToken(), Map.of("decision", "CONFIRM_DEFECTIVE"));
    return row;
  }

  @Test
  void goodsACustomerBroughtBackDamagedGoToTheSupplierWithADebitNote() {
    String p = product(0);
    Map bill = buy(p, null, false);
    long[] before = profit();
    Map row = customerBringsBackDamaged(p, 2);
    profitChanged(before, -20000);
    var done = post("/api/v1/admin/stock/defective/" + row.get("id") + "/resolve", adminToken(), Map.of("action", "RETURN_TO_SUPPLIER"));
    assertThat((String) done.getBody().get("supplierNote")).startsWith("DN-");
    assertThat(due(bill)).isEqualTo(80000);
    assertThat(stock(p)).isEqualTo(8);
    profitChanged(before, 0);
  }

  @Test
  void damagedGoodsWithoutAPurchaseBillAreMarkedButMakeNoDebitNote() {
    Map row = customerBringsBackDamaged(product(5), 1);
    var done = post("/api/v1/admin/stock/defective/" + row.get("id") + "/resolve", adminToken(), Map.of("action", "RETURN_TO_SUPPLIER"));
    assertThat(done.getBody()).containsEntry("status", "RETURNED_TO_SUPPLIER").containsEntry("supplierNote", "");
  }
}
