package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.report.export.ListExportService;
import com.vijay.mall.report.export.ReportExportService;
import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/** 100 kg of a loose item is stored as 100000 g: lists, downloads and alerts say 100 kg, a packet with the unit kg stays a count. */
@SuppressWarnings({"unchecked", "rawtypes"})
class LooseStockTextIT extends IntegrationTestBase {
  @Autowired private ListExportService lists;
  @Autowired private ReportExportService reports;

  private String product(String name, String soldBy, int stock) {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    String id = (String) post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", name, "nameGu", "Item",
        "mrpPaise", 14000, "pricePaise", 12000, "unit", "kg", "packSize", "1 kg", "qtyOnHand", 0, "lowThreshold", 200000)).getBody().get("id");
    var r = call(HttpMethod.PUT, "/api/v1/admin/products/" + id + "/pos", adminToken(), Map.of("soldBy", soldBy, "gstPercent", 0), null);
    assertThat(r.getStatusCode().is2xxSuccessful()).as(String.valueOf(r.getBody())).isTrue();
    var b = call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("gstMode", "NONE", "supplierName", "Loose " + UUID.randomUUID(),
        "items", List.of(Map.of("productId", id, "qty", stock, "unitCostPaise", 9, "sellingPricePaise", 12000, "mrpPaise", 14000,
            "expiryDate", LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(20).toString()))), UUID.randomUUID().toString());
    assertThat(b.getStatusCode().is2xxSuccessful()).as(String.valueOf(b.getBody())).isTrue();
    return id;
  }

  @Test
  void looseStockReadsInKilogramsEverywhere() {
    String tag = UUID.randomUUID().toString().substring(0, 8), loose = "Mug Dal " + tag, packed = "Packet Dal " + tag;
    String id = product(loose, "WEIGHT", 100000);
    product(packed, "UNIT", 58);
    List<Map> rows = (List<Map>) get("/api/v1/admin/products?q=" + tag, adminToken()).getBody().get("items");
    assertThat(rows).hasSize(2);
    for (Map r : rows) assertThat(r.get("soldBy")).isEqualTo(id.equals(r.get("id")) ? "WEIGHT" : "UNIT");
    assertThat(get("/api/v1/admin/products/" + id, adminToken()).getBody()).containsEntry("soldBy", "WEIGHT").containsEntry("qtyOnHand", 100000);

    assertThat(String.valueOf(lists.products(tag, null, "all"))).contains("100 kg").contains("58").doesNotContain("100000");
    assertThat(String.valueOf(reports.stockMovements(UUID.fromString(id), null, null))).contains("+100 kg").doesNotContain("100000");
    String value = "/api/v1/admin/stock/valuation?groupBy=product&size=50";
    assertThat((List<Map>) ((Map) get(value, adminToken()).getBody().get("rows")).get("items")).filteredOn(r -> String.valueOf(r.get("name")).contains(tag))
        .extracting(r -> r.get("qtyText")).containsExactlyInAnyOrder("100 kg", "58");
    assertThat(String.valueOf(((Map) get(value, adminToken()).getBody().get("total")).get("qtyText"))).contains("kg");
    assertThat(String.valueOf(reports.valuation("product"))).contains(loose + ", 100 kg,").contains(packed + ", 58,");
    assertThat(String.valueOf(reports.purchaseRegister(null, null, null, UUID.fromString(id), null))).contains(loose + ", 100 kg, Money[paise=9000]");
    assertThat(String.valueOf(reports.expiry(null, null))).contains(", 100 kg, Money[paise=9000], Money[paise=900000]").contains(", 58, Money[paise=9], ");
    List<Map> low = getList("/api/v1/admin/stock/low?limit=200", adminToken()).stream().map(m -> (Map) m).filter(m -> String.valueOf(m.get("name")).contains(tag)).toList();
    assertThat(low).extracting(m -> m.get("qtyText")).containsExactlyInAnyOrder("100 kg", "58");
  }
}
