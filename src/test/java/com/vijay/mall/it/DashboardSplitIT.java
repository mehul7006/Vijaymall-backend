package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** The dashboard shows counter and online sales apart and together, for today, each of the last seven days and the best sellers. */
@SuppressWarnings({"unchecked", "rawtypes"})
class DashboardSplitIT extends IntegrationTestBase {
  private long n(Object o) { return ((Number) o).longValue(); }

  @Test
  void counterAndOnlineAreShownApartAndTogether() {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    String p = (String) post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", "Dash Item " + UUID.randomUUID(),
        "nameGu", "વસ્તુ", "mrpPaise", 990000, "pricePaise", 990000, "unit", "pack", "packSize", "1", "qtyOnHand", 5)).getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, 0, '', now())", p);
    String cashier = token("cashier@vijaysupermall.local");
    Map cart = Map.of("items", List.of(Map.of("productId", p, "qty", 1)));
    long total = n(post("/api/v1/pos/quote", cashier, cart).getBody().get("totalPaise"));
    assertThat(call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments", List.of(Map.of("mode", "CASH", "amountPaise", total))),
        UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CREATED);

    Map d = get("/api/v1/admin/dashboard", adminToken()).getBody();
    List<Map> days = (List<Map>) d.get("last7Days");
    assertThat(days).hasSize(7);
    for (Map day : days) assertThat(n(day.get("salesPaise"))).isEqualTo(n(day.get("storePaise")) + n(day.get("onlinePaise")));
    Map today = days.getLast();
    assertThat(n(today.get("storePaise"))).isEqualTo(n(d.get("posSalesTodayPaise")));
    assertThat(n(today.get("onlinePaise"))).isEqualTo(n(d.get("salesTodayPaise")));
    List<Map> top = (List<Map>) d.get("topProducts");
    assertThat(top).hasSizeLessThanOrEqualTo(5);
    for (Map t : top) assertThat(n(t.get("totalPaise"))).isEqualTo(n(t.get("storePaise")) + n(t.get("onlinePaise")));
  }
}
