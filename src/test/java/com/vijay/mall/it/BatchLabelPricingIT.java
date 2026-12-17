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

/** Old and new stock on one rack: a scanned batch label bills that batch's price and takes that batch's units. */
@SuppressWarnings({"unchecked", "rawtypes"})
class BatchLabelPricingIT extends IntegrationTestBase {
  private long n(Object o) { return ((Number) o).longValue(); }

  @org.junit.jupiter.api.AfterEach
  void tidy() { jdbc.update("update product set active = false where name_en like 'Rack Item %'"); }

  private String product() {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    String id = (String) post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", "Rack Item " + UUID.randomUUID(),
        "nameGu", "વસ્તુ", "mrpPaise", 4000, "pricePaise", 3000, "unit", "pack", "packSize", "1 kg", "qtyOnHand", 0)).getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, 0, '', now())", id);
    var r = call(HttpMethod.PUT, "/api/v1/admin/variants/" + id + "/lot-settings", adminToken(), Map.of("lotPriced", true, "trackExpiry", false), null);
    assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
    return id;
  }

  private void receive(String product, int qty, long cost, long price, String batch) {
    Map<String, Object> item = new HashMap<>(Map.of("productId", product, "qty", qty, "unitCostPaise", cost, "sellingPricePaise", price,
        "mrpPaise", 4000, "batchNo", batch));
    var res = call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Rack Supplier", "items", List.of(item)),
        UUID.randomUUID().toString());
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
  }

  /** A batch label code as the label screen saves it. */
  private String label(String product, String batch) {
    String code = "BT" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    jdbc.update("insert into batch_barcode (code, product_id, batch_no, created_at) values (?, ?::uuid, ?, now())", code, product, batch);
    return code;
  }

  private int left(String product, String batch) {
    return jdbc.queryForObject("select qty_remaining from stock_lot where product_id = ?::uuid and batch_no = ?", Integer.class, product, batch);
  }

  @Test
  void theNewBatchLabelBillsTheNewPriceWhileOldStockIsStillOnTheRack() {
    String p = product();
    receive(p, 10, 2000, 3000, "OLD1"); // 14 Dec: cost 20, sells at 30
    receive(p, 10, 2500, 3500, "NEW1"); // today: cost 25, sells at 35
    String oldLabel = label(p, "OLD1");
    String newLabel = label(p, "NEW1");
    String cashier = token("cashier@vijaysupermall.local");

    // scanning the new pack's label shows the new batch and its price
    Map scan = get("/api/v1/pos/barcode/" + newLabel, cashier).getBody();
    Map batch = (Map) scan.get("batch");
    assertThat(batch).containsEntry("batchNo", "NEW1").containsEntry("code", newLabel);
    assertThat(n(batch.get("pricePaise"))).isEqualTo(3500);
    assertThat(n(batch.get("qtyLeft"))).isEqualTo(10);
    assertThat(n(scan.get("linePaise"))).isEqualTo(3500);

    // one new pack, one old pack and one pack scanned by its plain product id: three lines at the right prices
    Map cart = Map.of("items", List.of(Map.of("productId", p, "qty", 1, "batchCode", newLabel), Map.of("productId", p, "qty", 1, "batchCode", oldLabel),
        Map.of("productId", p, "qty", 1)));
    var quote = post("/api/v1/pos/quote", cashier, cart);
    assertThat(quote.getStatusCode()).as(String.valueOf(quote.getBody())).isEqualTo(HttpStatus.OK);
    List<Map> lines = (List<Map>) quote.getBody().get("lines");
    assertThat(lines).extracting(l -> l.get("batchCode"), l -> n(l.get("unitPricePaise"))).containsExactlyInAnyOrder(
        org.assertj.core.groups.Tuple.tuple(newLabel, 3500L), org.assertj.core.groups.Tuple.tuple(oldLabel, 3000L),
        org.assertj.core.groups.Tuple.tuple(null, 3000L));
    long total = n(quote.getBody().get("totalPaise"));
    assertThat(total).isEqualTo(9500);

    var sale = call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments", List.of(Map.of("mode", "CASH", "amountPaise", total))),
        UUID.randomUUID().toString());
    assertThat(sale.getStatusCode()).as(String.valueOf(sale.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(left(p, "NEW1")).as("the new pack came out of the new batch").isEqualTo(9);
    assertThat(left(p, "OLD1")).as("the old label and the plain scan came out of the old batch").isEqualTo(8);
    assertThat(jdbc.queryForObject("select sum(cost_paise) from pos_sale_item where sale_id = ?::uuid", Long.class, sale.getBody().get("id")))
        .as("cost 25 + 20 + 20").isEqualTo(6500);
  }

  @Test
  void aSoldOutBatchLabelFallsBackToTheUsualPrice() {
    String p = product();
    receive(p, 2, 2000, 3000, "GONE");
    receive(p, 5, 2500, 3500, "NEXT");
    String gone = label(p, "GONE");
    String cashier = token("cashier@vijaysupermall.local");
    Map plain = Map.of("items", List.of(Map.of("productId", p, "qty", 2)));
    long t = n(post("/api/v1/pos/quote", cashier, plain).getBody().get("totalPaise"));
    assertThat(call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", plain, "payments", List.of(Map.of("mode", "CASH", "amountPaise", t))),
        UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CREATED);

    Map scan = get("/api/v1/pos/barcode/" + gone, cashier).getBody();
    assertThat(scan.get("batch")).as("batch sold out: billed the usual way").isNull();
    var quote = post("/api/v1/pos/quote", cashier, Map.of("items", List.of(Map.of("productId", p, "qty", 1, "batchCode", gone))));
    Map line = ((List<Map>) quote.getBody().get("lines")).getFirst();
    assertThat(n(line.get("unitPricePaise"))).isEqualTo(3500);
    assertThat(line.get("batchCode")).isNull();
  }
}
