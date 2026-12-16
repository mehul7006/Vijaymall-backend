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

/**
 * Packed-goods labels against real PostgreSQL: each purchase keeps its own batch, packing date and expiry; labels print the newest
 * purchase that still has stock; the veg mark and the shop details are printed on the 100 x 50 mm roll.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class LabelDetailsIT extends IntegrationTestBase {
  private static final String ROLL_100X50 = "00000000-0000-0000-0000-00000000a005";

  @org.junit.jupiter.api.AfterEach
  void tidy() { jdbc.update("update product set active = false where name_en like 'Label Item %'"); }

  private String product() {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    var res = post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", "Label Item " + UUID.randomUUID().toString().substring(0, 6),
        "nameGu", "akhrot", "mrpPaise", 45000, "pricePaise", 38500, "unit", "pack", "packSize", "250 g", "qtyOnHand", 0));
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
    String id = (String) res.getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, 0, '', now())", id);
    return id;
  }

  private Map receive(String product, String packedOn, String expiry, String batch) {
    Map<String, Object> item = new HashMap<>(Map.of("productId", product, "qty", 5, "unitCostPaise", 30000, "mrpPaise", 45000));
    item.put("packedOn", packedOn);
    item.put("expiryDate", expiry);
    item.put("batchNo", batch);
    var res = call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Label Supplier", "items", List.of(item)),
        UUID.randomUUID().toString());
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
    return res.getBody();
  }

  private String label(String product) {
    var res = post("/api/v1/admin/labels", adminToken(), Map.of("templateId", ROLL_100X50, "mode", "JSON",
        "items", List.of(Map.of("variantId", product, "copies", 1))));
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.OK);
    return res.getBody().toString();
  }

  @Test
  void eachPurchaseKeepsItsOwnDates_andLabelsPrintTheNewestOneWithTheShopDetails() {
    String p = product();
    var first = receive(p, "2026-11-02", "2027-01-15", "OLD1");
    assertThat(((List<Map>) first.get("items")).getFirst()).containsEntry("packedOn", "2026-11-02");
    assertThat(label(p)).contains(": 02/11/2026", ": 15/01/2027", ": OLD1");

    receive(p, "2026-12-16", "2027-01-30", "NEW2");
    // the old stock keeps its own expiry; the new stock has its own
    assertThat(jdbc.queryForList("select expiry_date::text from stock_lot where product_id = ?::uuid order by received_at, created_at", String.class, p))
        .containsExactly("2027-01-15", "2027-01-30");
    assertThat(label(p)).contains(": 16/12/2026", ": 30/01/2027", ": NEW2").doesNotContain("OLD1");

    // veg mark and shop details
    var mark = call(HttpMethod.PUT, "/api/v1/admin/labels/marks/" + p, adminToken(), Map.of("mark", "VEG"), null);
    assertThat(mark.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat((Map) get("/api/v1/admin/labels/marks?variantIds=" + p, adminToken()).getBody()).containsEntry(p, "VEG");
    // shop details come from Shop settings: a change there shows on the next label
    var shop = call(HttpMethod.PUT, "/api/v1/admin/shop-settings", adminToken(), Map.of("shopName", "Vijay Super Mall", "phone", "9800000001",
        "fssaiLicence", "10000000000001", "area", "Odhav"), null);
    assertThat(shop.getStatusCode()).as(String.valueOf(shop.getBody())).isEqualTo(HttpStatus.OK);
    assertThat((Map) shop.getBody()).containsEntry("fssaiLicence", "10000000000001").containsEntry("area", "Odhav");
    assertThat(label(p)).contains("PURE VEG", "Repacked By : VIJAY SUPER MALL, ODHAV", "Mo.no : 9800000001", "Fssai Lic no. 10000000000001",
        "Rs 385.00 / only", "MRP", "Rs 450.00 /-");
    assertThat(call(HttpMethod.PUT, "/api/v1/admin/labels/marks/" + p, adminToken(), Map.of("mark", "NONE"), null).getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(label(p)).doesNotContain("PURE VEG");
    assertThat(call(HttpMethod.PUT, "/api/v1/admin/labels/marks/" + p, adminToken(), Map.of("mark", "SPICY"), null).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(call(HttpMethod.PUT, "/api/v1/admin/labels/marks/" + UUID.randomUUID(), adminToken(), Map.of("mark", "VEG"), null).getStatusCode())
        .isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void aPackingDateAfterTheExpiryIsRefused() {
    String p = product();
    Map<String, Object> item = new HashMap<>(Map.of("productId", p, "qty", 1, "unitCostPaise", 100, "packedOn", "2027-02-01", "expiryDate", "2027-01-01"));
    var res = call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Label Supplier", "items", List.of(item)),
        UUID.randomUUID().toString());
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }

  @Test
  void batchBarcodes_scanTheNewCodeFirstAndOlderBarcodesStillWork() {
    String p = product();
    jdbc.update("update product_pos set plu = '1629' where product_id = ?::uuid", p);
    receive(p, "2026-11-02", "2027-11-01", "VSM2027");
    String old = label(p); // the product's own barcode (before switching on batch codes)
    String own = jdbc.queryForObject("select code from product_barcode where product_id = ?::uuid limit 1", String.class, p);
    assertThat(old).contains("payload=" + own);

    var cfg = call(HttpMethod.PUT, "/api/v1/admin/config", adminToken(), Map.of("changes", List.of(Map.of("key", "barcode.labelCode", "value", "BATCH"),
        Map.of("key", "barcode.labelCodeParts", "value", "PRODUCT,VARIANT,BATCH"))), null);
    assertThat(cfg.getStatusCode()).as(String.valueOf(cfg.getBody())).isEqualTo(HttpStatus.OK);
    try {
      String printed = label(p);
      assertThat(printed).contains("payload=1629-250G-VSM2027", "CODE128");
      assertThat(label(p)).contains("payload=1629-250G-VSM2027"); // the same batch gives the same code
      String cashier = token("cashier@vijaysupermall.local");
      var scan = get("/api/v1/pos/barcode/1629-250G-VSM2027", cashier);
      assertThat(scan.getStatusCode()).as(String.valueOf(scan.getBody())).isEqualTo(HttpStatus.OK);
      assertThat(scan.getBody().toString()).contains(p);
      assertThat(get("/api/v1/pos/barcode/1629-250g-vsm2027", cashier).getStatusCode()).isEqualTo(HttpStatus.OK); // caps lock off
      // labels printed before still scan
      var older = get("/api/v1/pos/barcode/" + own, cashier);
      assertThat(older.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(older.getBody().toString()).contains(p);
    } finally {
      call(HttpMethod.PUT, "/api/v1/admin/config", adminToken(), Map.of("changes", List.of(Map.of("key", "barcode.labelCode", "value", "PRODUCT"))), null);
    }
  }

  @Test
  void templatePreview_showsTheStickerAsItPrints_andSaysWhenItDoesNotFit() {
    Map<String, Object> fields = new HashMap<>(Map.of("shopName", false, "productName", "EN", "packSize", true, "mrp", true, "price", true,
        "packedOn", true, "bestBefore", true, "batchNo", true, "pricePerUnit", false, "fontSize", 9));
    fields.put("alignment", "CENTER");
    var big = post("/api/v1/admin/label-templates/preview", adminToken(), Map.of("kind", "THERMAL", "widthMm", 100, "heightMm", 50, "fields", fields));
    assertThat(big.getStatusCode()).as(String.valueOf(big.getBody())).isEqualTo(HttpStatus.OK);
    assertThat((Map) big.getBody()).containsEntry("fits", true);
    assertThat(big.getBody().toString()).contains("PKD", "MRP : Rs 450.00 /-", "Rs 385.00 / only", "type=barcode");
    assertThat(jdbc.queryForObject("select count(*) from label_template where name = 'Preview'", Integer.class)).isZero();

    fields.put("fontSize", 24);
    var tiny = post("/api/v1/admin/label-templates/preview", adminToken(), Map.of("kind", "THERMAL", "widthMm", 25, "heightMm", 12, "fields", fields));
    assertThat(tiny.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat((Map) tiny.getBody()).containsEntry("fits", false);

    String p = product();
    var real = post("/api/v1/admin/label-templates/preview?variantId=" + p, adminToken(), Map.of("kind", "THERMAL", "widthMm", 100, "heightMm", 50, "fields", fields));
    assertThat(real.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(real.getBody().toString()).contains("LABEL ITEM");
    assertThat(jdbc.queryForObject("select count(*) from product_barcode where product_id = ?::uuid", Integer.class, p)).isZero(); // nothing made
  }
}
