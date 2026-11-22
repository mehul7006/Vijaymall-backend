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

/** How a return to a supplier is settled: kept as credit for the next payment, or paid back by the supplier at once. Against real PostgreSQL. */

@SuppressWarnings({"unchecked", "rawtypes"})
class ReturnSettlementIT extends IntegrationTestBase {

  private static long n(Object o) { return ((Number) o).longValue(); }

  // ---------- returns to a supplier ----------
  private static final String P = "/api/v1/admin/purchases";

  private Map purchase(boolean paid) {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    Object product = post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", "Settle Item " + UUID.randomUUID(), "nameGu", "Item",
        "mrpPaise", 20000, "pricePaise", 18000, "unit", "pack", "packSize", "1 kg", "qtyOnHand", 0)).getBody().get("id");
    Map<String, Object> body = new HashMap<>(Map.of("supplierName", "Settle Supplier " + UUID.randomUUID().toString().substring(0, 6), "gstMode", "NONE",
        "invoiceNo", "INV-" + UUID.randomUUID().toString().substring(0, 6), "items", List.of(Map.of("productId", product, "qty", 3, "unitCostPaise", 10000))));
    if (paid) body.putAll(Map.of("paymentStatus", "PAID", "paymentMode", "CASH"));
    var res = call(HttpMethod.POST, P, adminToken(), body, UUID.randomUUID().toString());
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
    return res.getBody();
  }

  private ResponseEntity<Map> sendBack(Map purchase, String settleMode) {
    Object line = ((List<Map>) purchase.get("items")).getFirst().get("id");
    Map<String, Object> body = new HashMap<>(Map.of("items", List.of(Map.of("purchaseItemId", line, "qty", 1)), "reason", "damaged"));
    if (settleMode != null) body.put("settleMode", settleMode);
    return call(HttpMethod.POST, P + "/" + purchase.get("id") + "/returns", adminToken(), body, UUID.randomUUID().toString());
  }

  private long supplierCredit(Map purchase) {
    return n(jdbc.queryForObject("select coalesce(sum(-due_paise), 0) from purchase where supplier_id = ?::uuid and due_paise < 0", Long.class,
        purchase.get("supplierId").toString()));
  }

  @Test
  void aSupplierReturnIsKeptAsCreditOrPaidBackAtOnce() {
    // paid delivery, supplier pays the return back in cash now: no credit is left
    Map paid = purchase(true);
    var cash = sendBack(paid, "CASH");
    assertThat(cash.getStatusCode()).as(String.valueOf(cash.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(cash.getBody()).containsEntry("settleMode", "CASH");
    assertThat(n(cash.getBody().get("refundedPaise"))).isEqualTo(10000);
    assertThat(n(cash.getBody().get("dueReducedPaise"))).isZero();
    assertThat(n(cash.getBody().get("creditKeptPaise"))).isZero();
    assertThat(supplierCredit(paid)).isZero();

    // the default keeps it as credit for the next payment
    var kept = sendBack(paid, null);
    assertThat(kept.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(kept.getBody()).containsEntry("settleMode", "CREDIT_NOTE");
    assertThat(n(kept.getBody().get("creditKeptPaise"))).isEqualTo(10000);
    assertThat(supplierCredit(paid)).isEqualTo(10000);

    // an unpaid delivery: the return only lowers what is owed, nothing is refunded
    Map unpaid = purchase(false);
    var owed = sendBack(unpaid, "UPI");
    assertThat(owed.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(n(owed.getBody().get("dueReducedPaise"))).isEqualTo(10000);
    assertThat(n(owed.getBody().get("refundedPaise"))).isZero();
    assertThat(owed.getBody()).containsEntry("settleMode", "CREDIT_NOTE");

    assertThat(sendBack(unpaid, "GIFT").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }
}
