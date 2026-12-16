package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** The monthly GST computation against real PostgreSQL: purchases and counter sales by rate, a return, the Excel file and the e-mail checks. */
@SuppressWarnings({"unchecked", "rawtypes"})
class GstComputationIT extends IntegrationTestBase {
  private final String month = YearMonth.now(ZoneId.of("Asia/Kolkata")).toString();

  @org.junit.jupiter.api.AfterEach
  void tidy() { jdbc.update("update product set active = false where name_en like 'Gst Item %'"); }

  private String product(int gst) {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    var res = post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", "Gst Item " + UUID.randomUUID(), "nameGu", "વસ્તુ",
        "mrpPaise", 11800, "pricePaise", 11800, "unit", "pack", "packSize", "1 kg", "qtyOnHand", 0));
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
    String id = (String) res.getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, ?, '', now())", id, gst);
    return id;
  }

  /** The 18 % row of one side (inward / outward), or zeros. */
  private Map<String, Number> row18(String side) {
    Map c = (Map) get("/api/v1/admin/reports/gst-computation?month=" + month, adminToken()).getBody().get("computation");
    for (Map r : (List<Map>) ((Map) c.get(side)).get("rows")) {
      if (((Number) r.get("gstPercent")).doubleValue() == 18) return r;
    }
    return Map.of("taxablePaise", 0, "sgstPaise", 0, "cgstPaise", 0);
  }

  private long n(Map<String, Number> m, String k) { return m.get(k).longValue(); }

  @Test
  void purchasesAndSalesByRate_lessReturns_asExcelAndByMail() {
    var in0 = row18("inward");
    var out0 = row18("outward");
    String p = product(18);
    Map<String, Object> item = new HashMap<>(Map.of("productId", p, "qty", 10, "unitCostPaise", 10000, "gstPercent", 18));
    var purchase = call(HttpMethod.POST, "/api/v1/admin/purchases", adminToken(), Map.of("supplierName", "Gst Supplier", "items", List.of(item)),
        UUID.randomUUID().toString());
    assertThat(purchase.getStatusCode()).as(String.valueOf(purchase.getBody())).isEqualTo(HttpStatus.CREATED);
    var in1 = row18("inward");
    assertThat(n(in1, "taxablePaise") - n(in0, "taxablePaise")).isEqualTo(100000);
    assertThat(n(in1, "cgstPaise") - n(in0, "cgstPaise")).isEqualTo(9000);
    assertThat(n(in1, "sgstPaise") - n(in0, "sgstPaise")).isEqualTo(9000);

    // two sold at Rs 118 incl. 18 %: taxable 200, CGST 18, SGST 18
    String cashier = token("cashier@vijaysupermall.local");
    Map cart = Map.of("items", List.of(Map.of("productId", p, "qty", 2)));
    long total = ((Number) post("/api/v1/pos/quote", cashier, cart).getBody().get("totalPaise")).longValue();
    var sale = call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments", List.of(Map.of("mode", "CASH", "amountPaise", total))),
        UUID.randomUUID().toString());
    assertThat(sale.getStatusCode()).as(String.valueOf(sale.getBody())).isEqualTo(HttpStatus.CREATED);
    var out1 = row18("outward");
    assertThat(n(out1, "taxablePaise") - n(out0, "taxablePaise")).isEqualTo(20000);
    assertThat(n(out1, "cgstPaise") - n(out0, "cgstPaise")).isEqualTo(1800);

    // one comes back: the month shows one sold
    String saleItem = jdbc.queryForObject("select id::text from pos_sale_item where sale_id = ?::uuid", String.class, sale.getBody().get("id"));
    var ret = call(HttpMethod.POST, "/api/v1/pos/sales/" + sale.getBody().get("id") + "/returns", cashier,
        Map.of("items", List.of(Map.of("saleItemId", saleItem, "qty", 1)), "reason", "test"), UUID.randomUUID().toString());
    assertThat(ret.getStatusCode()).as(String.valueOf(ret.getBody())).isEqualTo(HttpStatus.CREATED);
    var out2 = row18("outward");
    assertThat(n(out2, "taxablePaise") - n(out0, "taxablePaise")).isEqualTo(10000);

    // the Excel file
    var excel = client().get().uri("/api/v1/admin/reports/gst-computation/excel?month=" + month).header("Authorization", "Bearer " + adminToken())
        .retrieve().toEntity(byte[].class);
    assertThat(excel.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(excel.getHeaders().getFirst("Content-Disposition")).contains("GST_COMPUTATION_" + month + ".xlsx");
    assertThat(new String(excel.getBody(), 0, 2)).isEqualTo("PK");

    // e-mail without the CA's address: a clear message
    call(HttpMethod.PUT, "/api/v1/admin/config", adminToken(), Map.of("changes", List.of(Map.of("key", "gstReport.caEmail", "value", ""))), null);
    var send = post("/api/v1/admin/reports/gst-computation/send?month=" + month, adminToken(), null);
    assertThat(send.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(send.getBody().toString()).contains("CA_EMAIL_MISSING");

    assertThat(get("/api/v1/admin/reports/gst-computation?month=2099-01", adminToken()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get("/api/v1/admin/reports/gst-computation?month=" + month, cashier).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }
}
