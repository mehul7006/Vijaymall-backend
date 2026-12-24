package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** The selling price is compulsory on a purchase and becomes the product's price in Inventory. */
@SuppressWarnings({"unchecked", "rawtypes"})
class PurchasePriceRequiredIT extends IntegrationTestBase {

  private void required(boolean on) {
    var r = call(HttpMethod.PUT, "/api/v1/admin/config", adminToken(),
        Map.of("changes", List.of(Map.of("key", "purchase.sellingPriceRequired", "value", String.valueOf(on)))), null);
    assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
  }

  @BeforeEach
  void on() { required(true); }

  @AfterEach
  void off() {
    required(false);
    jdbc.update("update product set active = false where name_en like 'Priced Item %'");
  }

  private String product() {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    return (String) post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", "Priced Item " + UUID.randomUUID(),
        "nameGu", "વસ્તુ", "mrpPaise", 5000, "pricePaise", 5000, "unit", "pack", "packSize", "1", "qtyOnHand", 0)).getBody().get("id");
  }

  private ResponseEntity<Map> buy(String product, Long price, Long mrp) {
    Map<String, Object> line = new HashMap<>(Map.of("productId", product, "qty", 5, "unitCostPaise", 3000, "gstPercent", 5));
    if (price != null) line.put("sellingPricePaise", price);
    if (mrp != null) line.put("mrpPaise", mrp);
    return call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Price Supplier", "items", List.of(line)),
        UUID.randomUUID().toString());
  }

  private long[] prices(String product) {
    return jdbc.queryForObject("select price_paise, mrp_paise from product where id = ?::uuid", (r, i) -> new long[] {r.getLong(1), r.getLong(2)}, product);
  }

  private int stock(String product) {
    return jdbc.queryForObject("select coalesce(sum(qty_on_hand), 0) from inventory where product_id = ?::uuid", Integer.class, product);
  }

  @Test
  void refusedWithoutAPriceAndSavedToTheProductWithOne() {
    String p = product();
    var refused = buy(p, null, null);
    assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat((Map) ((Map) refused.getBody().get("details")).get("fields")).containsKey("items[0].sellingPricePaise");
    assertThat(buy(p, 0L, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(stock(p)).isZero();

    assertThat(buy(p, 4500L, null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(prices(p)).containsExactly(4500, 5000);
    assertThat(buy(p, 6000L, 6500L).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(prices(p)).containsExactly(6000, 6500);

    // above the MRP: nothing at all is saved
    assertThat(buy(p, 7000L, null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(prices(p)).containsExactly(6000, 6500);
    assertThat(stock(p)).isEqualTo(10);
  }

  private byte[] printLot(String product, String lot, Object copies) {
    var r = client().post().uri("/api/v1/admin/labels").headers(h -> h.setBearerAuth(adminToken())).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
        .body(Map.of("templateId", "00000000-0000-0000-0000-00000000a001", "mode", "JSON", "items",
            List.of(Map.of("variantId", product, "copies", copies, "lotId", lot)))).retrieve().toEntity(byte[].class);
    assertThat(r.getStatusCode()).as(new String(r.getBody() == null ? new byte[0] : r.getBody())).isEqualTo(HttpStatus.OK);
    return r.getBody();
  }

  private String codeOf(String lot) { return jdbc.queryForObject("select code from batch_barcode where lot_id = ?::uuid", String.class, lot); }

  private String lotAt(String product, long price) {
    return jdbc.queryForObject("select id::text from stock_lot where product_id = ?::uuid and price_paise = ?", String.class, product, price);
  }

  /** Bought at 10 to sell at 20, then at 15 to sell at 25: Inventory shows 25 at once and each delivery's own barcode bills its own price. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void theLatestPriceIsInInventoryAndEveryLotsBarcodeBillsItsOwnPrice(boolean lotPriced) {
    String admin = adminToken(), cashier = token("cashier@vijaysupermall.local");
    String p = product();
    jdbc.update("update product set lot_priced = ? where id = ?::uuid", lotPriced, p);
    assertThat(buy(p, 2000L, null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(prices(p)[0]).isEqualTo(2000);
    assertThat(buy(p, 2500L, null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(prices(p)[0]).as("the newest price, although the older stock is still there").isEqualTo(2500);

    // the list to choose from: each delivery with its purchase price and selling price
    List<Map> lots = (List<Map>) get("/api/v1/admin/variants/" + p + "/lots?onlyOpen=true", admin).getBody().get("items");
    assertThat(lots).extracting(l -> ((Number) l.get("pricePaise")).longValue()).containsExactly(2500L, 2000L);
    assertThat(lots).allSatisfy(l -> assertThat(((Number) l.get("unitCost")).longValue()).isGreaterThan(0));

    String oldLot = lotAt(p, 2000), newLot = lotAt(p, 2500);
    assertThat(new String(printLot(p, oldLot, "fromStock"))).contains("20").contains(codeOf(oldLot));
    printLot(p, newLot, 1);
    String oldCode = codeOf(oldLot), newCode = codeOf(newLot);
    assertThat(oldCode).matches("\\d{13}").isNotEqualTo(newCode);
    printLot(p, oldLot, 2);
    assertThat(codeOf(oldLot)).as("printing again gives the same barcode").isEqualTo(oldCode);

    assertThat(((Number) get("/api/v1/pos/barcode/" + oldCode, cashier).getBody().get("linePaise")).longValue()).isEqualTo(2000);
    assertThat(((Number) get("/api/v1/pos/barcode/" + newCode, cashier).getBody().get("linePaise")).longValue()).isEqualTo(2500);

    // both scanned, and one more rung by name: 20 + 25 + the Inventory price 25
    Map cart = Map.of("items", List.of(Map.of("productId", p, "qty", 1, "batchCode", newCode), Map.of("productId", p, "qty", 1, "batchCode", oldCode),
        Map.of("productId", p, "qty", 1)));
    Map quote = post("/api/v1/pos/quote", cashier, cart).getBody();
    assertThat((List<Map>) quote.get("lines")).extracting(l -> ((Number) l.get("unitPricePaise")).longValue()).containsExactly(2500L, 2000L, 2500L);
    assertThat(((Number) quote.get("totalPaise")).longValue()).isEqualTo(7000);
    var sale = call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments", List.of(Map.of("mode", "CASH", "amountPaise", 7000))),
        UUID.randomUUID().toString());
    assertThat(sale.getStatusCode()).as(String.valueOf(sale.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(jdbc.queryForObject("select qty_remaining from stock_lot where id = ?::uuid", Integer.class, newLot)).isEqualTo(4);
    assertThat(prices(p)[0]).as("a sale never puts the old price back").isEqualTo(2500);

    // the lot runs out by plain sales, but its label is still on a pack: the printed price is what is billed
    jdbc.update("update stock_lot set qty_remaining = 0 where id = ?::uuid", oldLot);
    assertThat(((Number) get("/api/v1/pos/barcode/" + oldCode, cashier).getBody().get("linePaise")).longValue()).isEqualTo(2000);

    // an offline till knows the codes too
    Map found = ((List<Map>) get("/api/v1/pos/products?q=" + oldCode, cashier).getBody().get("items")).getFirst();
    assertThat((List<Map>) found.get("lotCodes")).extracting(c -> c.get("code")).contains(oldCode, newCode);
  }

  @Test
  void stockFromBeforeThePurchaseKeepsItsPriceOnItsOwnLot() {
    String p = product();
    jdbc.update("update inventory set qty_on_hand = 3 where product_id = ?::uuid", p);
    jdbc.update("insert into stock_lot (id, product_id, received_at, qty_received, qty_remaining, unit_cost, cost_known, batch_no, source, created_at) "
        + "values (gen_random_uuid(), ?::uuid, now() - interval '1 day', 3, 3, 0, false, '', 'OPENING', now())", p);
    assertThat(buy(p, 4000L, null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(jdbc.queryForList("select price_paise from stock_lot where product_id = ?::uuid order by received_at", Long.class, p)).containsExactly(5000L, 4000L);
  }

  @Test
  void eachWeighedPackIsItsOwnLineAndPiecesAddUp() {
    String cashier = token("cashier@vijaysupermall.local");
    String loose = product(), piece = product();
    jdbc.update("insert into product_pos (product_id, sold_by, plu, gst_percent, hsn, updated_at) values (?::uuid, 'WEIGHT', ?, 0, '', now())", loose,
        String.valueOf(80_000 + new java.util.Random().nextInt(9_999)));
    Map quote = post("/api/v1/pos/quote", cashier, Map.of("items", List.of(Map.of("productId", loose, "qty", 500), Map.of("productId", loose, "qty", 200),
        Map.of("productId", piece, "qty", 1), Map.of("productId", piece, "qty", 1)))).getBody();
    assertThat((List<Map>) quote.get("lines")).extracting(l -> l.get("qty")).containsExactly(500, 200, 2);
  }
}
