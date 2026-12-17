package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** The admin's "expiry date compulsory on purchases" switch. */
class PurchaseExpiryRequiredIT extends IntegrationTestBase {

  private void required(boolean on) {
    var r = call(HttpMethod.PUT, "/api/v1/admin/config", adminToken(),
        Map.of("changes", List.of(Map.of("key", "purchase.expiryRequired", "value", String.valueOf(on)))), null);
    assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
  }

  @AfterEach
  void off() { required(false); }

  private String product() {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    return (String) post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", "Expiry Item " + UUID.randomUUID(),
        "nameGu", "વસ્તુ", "mrpPaise", 5000, "pricePaise", 5000, "unit", "pack", "packSize", "1 kg", "qtyOnHand", 0)).getBody().get("id");
  }

  private org.springframework.http.ResponseEntity<Map> buy(Map<String, Object>... lines) {
    return call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Expiry Supplier", "items", List.of(lines)),
        UUID.randomUUID().toString());
  }

  private Map<String, Object> line(String product, LocalDate expiry) {
    Map<String, Object> m = new HashMap<>(Map.of("productId", product, "qty", 5, "unitCostPaise", 3000, "gstPercent", 5));
    if (expiry != null) m.put("expiryDate", expiry.toString());
    return m;
  }

  @Test
  @SuppressWarnings("unchecked")
  void offByDefaultThenOnRefusesALineWithoutExpiry() {
    String a = product(), b = product();
    assertThat(buy(line(a, null)).getStatusCode()).isEqualTo(HttpStatus.CREATED); // off: expiry optional

    required(true);
    var refused = buy(line(a, LocalDate.now().plusMonths(6)), line(b, null));
    assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    Map<String, Object> fields = (Map<String, Object>) ((Map<String, Object>) refused.getBody().get("details")).get("fields");
    assertThat(fields).containsKey("items[1].expiryDate");
    assertThat(String.valueOf(fields.get("items[1].expiryDate"))).contains("Expiry date is required");

    assertThat(buy(line(a, LocalDate.now().plusMonths(6)), line(b, LocalDate.now().plusMonths(3))).getStatusCode()).isEqualTo(HttpStatus.CREATED);
  }
}
