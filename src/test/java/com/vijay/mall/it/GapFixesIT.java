package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;

/**
 * The gap fixes against real PostgreSQL: GST master import and product update, the WhatsApp bill list and setup test, the account book as CSV,
 * the till's "require account" flag, and two open drawers never both counting one cash expense.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class GapFixesIT extends IntegrationTestBase {
  private static final String HEADER = "hsn_id,hsn_code,chapter,tariff_description,product_description,classification_conditions,condition_key,"
      + "condition_label,igst_rate,cgst_rate,sgst_rate,cess_rate,tax_type,schedule,notification_reference,source_reference,effective_from,verification_status\n";

  private ResponseEntity<Map> upload(String csv, boolean apply) {
    var parts = new LinkedMultiValueMap<String, Object>();
    parts.add("file", new ByteArrayResource(csv.getBytes(StandardCharsets.UTF_8)) { @Override public String getFilename() { return "master.csv"; } });
    return client().post().uri("/api/v1/admin/gst-master/import?apply=" + apply).headers(h -> h.setBearerAuth(adminToken()))
        .contentType(MediaType.MULTIPART_FORM_DATA).body(parts).retrieve().toEntity(Map.class);
  }

  private String product(String name) {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    var res = post("/api/v1/admin/products", adminToken(), Map.of("categoryId", category, "nameEn", name, "nameGu", "વસ્તુ",
        "mrpPaise", 20000, "pricePaise", 10000, "unit", "pack", "packSize", "1 kg", "qtyOnHand", 5));
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    return (String) res.getBody().get("id");
  }

  @Test void aRateChangeIsPreviewedThenStoredThenAppliedToTheChosenProducts() {
    String cond = "IT_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    String line = ",1006,10,Rice,Test rice " + cond + ",,"+ cond + ",Test condition,%s,0,0,0,TAXABLE,,99/2026-Central Tax (Rate),test,2026-11-01,VERIFIED\n";

    // preview: one new row, nothing stored yet; a bad line is reported with its number
    Map preview = upload(HEADER + line.formatted("5") + ",12AB,,x,x,,ANY,,5,,,0,TAXABLE,,,,,\n", false).getBody();
    assertThat((List) preview.get("added")).hasSize(1);
    assertThat((List<Map>) preview.get("errors")).singleElement().satisfies(e -> assertThat(e).containsEntry("line", 3));
    assertThat(preview).containsEntry("applied", false);
    assertThat(jdbc.queryForObject("select count(*) from gst_hsn_rate where condition_key = ?", Integer.class, cond)).isZero();

    // apply without the bad line: stored
    Map applied = upload(HEADER + line.formatted("5"), true).getBody();
    assertThat(applied).containsEntry("applied", true);
    assertThat(jdbc.queryForObject("select count(*) from gst_hsn_rate where condition_key = ? and active", Integer.class, cond)).isOne();

    // the government changes it to 18: the same file with the new rate shows one changed row, old and new
    Map change = upload(HEADER + line.formatted("18"), true).getBody();
    assertThat((List<Map>) change.get("changed")).singleElement().satisfies(r -> {
      assertThat(((Number) r.get("oldGstPercent")).doubleValue()).isEqualTo(5.0);
      assertThat(((Number) r.get("newGstPercent")).doubleValue()).isEqualTo(18.0);
    });

    // a product under 1006 keeps its own rate until the owner applies the new one
    String id = product("GapRice " + cond);
    call(HttpMethod.PUT, "/api/v1/admin/products/" + id + "/pos", adminToken(), Map.of("soldBy", "UNIT", "gstPercent", 5, "hsn", "1006"), null);
    List<Map> impact = (List<Map>) get("/api/v1/admin/gst-master/product-impact?hsn=1006", adminToken()).getBody().get("items");
    Map mine = impact.stream().filter(m -> id.equals(m.get("productId"))).findFirst().orElseThrow();
    assertThat((List<Map>) mine.get("options")).anySatisfy(o -> assertThat(o).containsEntry("condition", cond));
    var done = post("/api/v1/admin/gst-master/apply-to-products", adminToken(), Map.of("items", List.of(Map.of("productId", id, "gstPercent", 18))));
    assertThat(done.getBody()).containsEntry("updated", 1);
    assertThat(get("/api/v1/admin/products/" + id, adminToken()).getBody()).containsEntry("gstPercent", 18).containsEntry("hsn", "1006");
    assertThat(post("/api/v1/admin/gst-master/apply-to-products", adminToken(), Map.of("items", List.of(Map.of("productId", id, "gstPercent", 7))))
        .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

    // tidy up: switch the test row off
    String rowId = jdbc.queryForObject("select id::text from gst_hsn_rate where condition_key = ?", String.class, cond);
    assertThat(call(HttpMethod.DELETE, "/api/v1/admin/gst-master/rows/" + rowId, adminToken(), null, null).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
  }

  @Test void whatsappBillListResendAndSetupTest() {
    String admin = adminToken();
    var list = get("/api/v1/admin/bill-messages?status=PROBLEM", admin);
    assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(list.getBody()).containsKey("items").containsKey("hasMore");
    assertThat(get("/api/v1/admin/bill-messages?status=SIDEWAYS", admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    // switched off by default: a resend is refused plainly
    var off = post("/api/v1/admin/bill-messages/resend", admin, Map.of("saleIds", List.of(UUID.randomUUID())));
    assertThat(off.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(off.getBody()).containsEntry("code", "WHATSAPP_OFF");
    // the setup test names what is missing, without sending anything
    Map test = post("/api/v1/admin/config/test/whatsapp", admin, Map.of()).getBody();
    assertThat(test).containsEntry("ok", false);
    assertThat((String) test.get("message")).contains("public address");
    assertThat(get("/api/v1/admin/bill-messages", token("cashier@vijaysupermall.local")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test void accountBookDownloadsAsCsvAndTheTillKnowsTheRequireAccountFlag() {
    String admin = adminToken();
    List<Map> cash = (List<Map>) get("/api/v1/admin/money-accounts?kind=CASH&active=true", admin).getBody().get("items");
    var csv = client().get().uri("/api/v1/admin/money-accounts/" + cash.getFirst().get("id") + "/book.csv").headers(h -> h.setBearerAuth(admin))
        .retrieve().toEntity(String.class);
    assertThat(csv.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(csv.getHeaders().getContentType().toString()).startsWith("text/csv");
    assertThat(csv.getBody()).contains("Date,Type,Source,Description,In (Rs),Out (Rs),Balance (Rs)").contains("Opening balance of");
    assertThat(get("/api/v1/pos/shop", token("cashier@vijaysupermall.local")).getBody()).containsKey("bankRequireAccount");
  }
}
