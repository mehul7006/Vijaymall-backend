package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** The day book: bills (cash, UPI, udhar), udhar received, supplier payments and expenses, split into cash and bank with totals. */
@SuppressWarnings({"unchecked", "rawtypes"})
class DayBookIT extends IntegrationTestBase {
  private static final String R = "/api/v1/admin/reports/day-book";
  private final String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();

  private long n(Object o) { return ((Number) o).longValue(); }

  private String uniq(String p) { return p + " " + UUID.randomUUID().toString().substring(0, 8); }

  private Map book() {
    var r = get(R + "?from=" + today + "&to=" + today, adminToken());
    assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
    return r.getBody();
  }

  private long total(Map b, String key) { return n(((Map) b.get("totals")).get(key)); }

  private Map lineWith(Map b, String list, String field, String value) {
    return ((List<Map>) b.get(list)).stream().filter(l -> value.equals(l.get(field))).findFirst()
        .orElseThrow(() -> new AssertionError("no " + field + "=" + value + " in " + b.get(list)));
  }

  private Map group(Map b, String list, String name) {
    return ((List<Map>) b.get(list)).stream().filter(g -> name.equals(g.get("name"))).findFirst()
        .orElseThrow(() -> new AssertionError("no " + name + " in " + b.get(list)));
  }

  private String sell(String cashier, String product, int qty, String mobile, List<Map<String, Object>> pays) {
    Map<String, Object> cart = new HashMap<>(Map.of("items", List.of(Map.of("productId", product, "qty", qty))));
    if (mobile != null) cart.put("customerMobile", mobile);
    var s = call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", cart, "payments", pays), UUID.randomUUID().toString());
    assertThat(s.getStatusCode()).as(String.valueOf(s.getBody())).isEqualTo(HttpStatus.CREATED);
    return (String) s.getBody().get("invoiceNo");
  }

  private static Map<String, Object> pay(String mode, long paise) { return Map.of("mode", mode, "amountPaise", paise); }

  @Test
  void billsSupplierPaymentsAndExpensesAddUpInCashAndBank() {
    Map before = book();
    String admin = adminToken();
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    String p = (String) post("/api/v1/admin/products", admin, Map.of("categoryId", category, "nameEn", uniq("Rojmel Item"), "nameGu", "વસ્તુ",
        "mrpPaise", 5000, "pricePaise", 5000, "unit", "pack", "packSize", "1", "qtyOnHand", 0)).getBody().get("id");
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, 0, '', now())", p);
    String supplier = uniq("Rojmel Supplier");
    var buy = call(HttpMethod.POST, "/api/v1/admin/purchases", admin, Map.of("supplierName", supplier, "invoiceNo", "SUP-77",
        "items", List.of(new HashMap<>(Map.of("productId", p, "qty", 20, "unitCostPaise", 3000, "gstPercent", 0)))), UUID.randomUUID().toString());
    assertThat(buy.getStatusCode()).as(String.valueOf(buy.getBody())).isEqualTo(HttpStatus.CREATED);
    Object purchase = buy.getBody().get("id");

    // money in: a cash bill, a split cash + UPI bill, an udhar bill, and part of the udhar paid back in cash
    String cashier = token("cashier@vijaysupermall.local");
    String cashBill = sell(cashier, p, 2, null, List.of(pay("CASH", 10_000)));
    String splitBill = sell(cashier, p, 3, null, List.of(pay("CASH", 5_000), pay("UPI", 10_000)));
    String mobile = "95" + String.format("%08d", (long) (Math.random() * 100_000_000L));
    assertThat(call(HttpMethod.PUT, "/api/v1/admin/credit/limit", admin, Map.of("mobile", mobile, "limitPaise", 100_000), null).getStatusCode())
        .isEqualTo(HttpStatus.OK);
    String udharBill = sell(cashier, p, 2, mobile, List.of(pay("CREDIT", 10_000)));
    var repaid = call(HttpMethod.POST, "/api/v1/pos/credit/payments", cashier, Map.of("customerMobile", mobile, "payments", List.of(pay("CASH", 4_000))),
        UUID.randomUUID().toString());
    assertThat(repaid.getStatusCode()).as(String.valueOf(repaid.getBody())).isEqualTo(HttpStatus.CREATED);

    // money out: the supplier paid 300 in cash and 200 by bank; rent paid from a cash account
    for (var m : List.of(Map.of("amountPaise", 30_000, "mode", "CASH", "reference", ""), Map.of("amountPaise", 20_000, "mode", "BANK", "reference", "NEFT1"))) {
      var r = call(HttpMethod.POST, "/api/v1/admin/purchases/" + purchase + "/payments", admin, m, UUID.randomUUID().toString());
      assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
    }
    var cashAcc = post("/api/v1/admin/money-accounts", admin, Map.of("name", uniq("Rojmel Cash"), "kind", "CASH")).getBody();
    String head = uniq("Rojmel Rent");
    String landlord = uniq("Landlord");
    Object headId = post("/api/v1/admin/expense-heads", admin, Map.of("name", head)).getBody().get("id");
    var e = post("/api/v1/admin/expenses", admin, Map.of("headId", headId, "amountPaise", 1_500, "moneyAccountId", cashAcc.get("id"), "paidTo", landlord));
    assertThat(e.getStatusCode()).as(String.valueOf(e.getBody())).isEqualTo(HttpStatus.CREATED);
    // switched off again at once so later tests still find "Cash drawer" as the only active cash account (the day book keeps counting it)
    assertThat(post("/api/v1/admin/money-accounts/" + cashAcc.get("id") + "/deactivate", admin, Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);

    Map after = book();
    assertThat(lineWith(after, "receipts", "ref", cashBill)).containsEntry("cashPaise", 10_000).containsEntry("bankPaise", 0)
        .containsEntry("kind", "COUNTER_BILL").containsEntry("party", "Walk-in customer");
    assertThat(lineWith(after, "receipts", "ref", splitBill)).containsEntry("cashPaise", 5_000).containsEntry("bankPaise", 10_000)
        .containsEntry("how", "Cash 50.00 + UPI 100.00");
    assertThat(lineWith(after, "receipts", "ref", udharBill)).containsEntry("cashPaise", 0).containsEntry("udharPaise", 10_000);
    assertThat(lineWith(after, "receipts", "ref", (String) repaid.getBody().get("receiptNo"))).containsEntry("kind", "UDHAR_RECEIVED").containsEntry("cashPaise", 4_000);

    assertThat(total(after, "receivedCashPaise") - total(before, "receivedCashPaise")).isEqualTo(10_000 + 5_000 + 4_000);
    assertThat(total(after, "receivedBankPaise") - total(before, "receivedBankPaise")).isEqualTo(10_000);
    assertThat(total(after, "udharGivenPaise") - total(before, "udharGivenPaise")).as("udhar is shown but not received").isEqualTo(10_000);
    assertThat(total(after, "paidCashPaise") - total(before, "paidCashPaise")).isEqualTo(30_000 + 1_500);
    assertThat(total(after, "paidBankPaise") - total(before, "paidBankPaise")).isEqualTo(20_000);
    assertThat(total(after, "netCashPaise")).isEqualTo(total(after, "receivedCashPaise") - total(after, "paidCashPaise"));

    Map sup = group(after, "suppliers", supplier);
    assertThat(sup).containsEntry("count", 2).containsEntry("cashPaise", 30_000).containsEntry("bankPaise", 20_000).containsEntry("totalPaise", 50_000);
    assertThat(lineWith(after, "payments", "party", landlord)).containsEntry("head", head).containsEntry("cashPaise", 1_500).containsEntry("kind", "EXPENSE");
    assertThat(group(after, "expenses", head)).containsEntry("cashPaise", 1_500);

    // closing = opening + received - paid, and yesterday's closing is today's opening
    for (String m : List.of("Cash", "Bank")) {
      assertThat(total(after, "closing" + m + "Paise")).isEqualTo(total(after, "opening" + m + "Paise") + total(after, "received" + m + "Paise")
          - total(after, "paid" + m + "Paise"));
    }
    String yesterday = LocalDate.parse(today).minusDays(1).toString();
    Map y = get(R + "?from=" + yesterday + "&to=" + yesterday, admin).getBody();
    assertThat(total(after, "openingCashPaise")).isEqualTo(total(y, "closingCashPaise"));
    assertThat(total(after, "openingBankPaise")).isEqualTo(total(y, "closingBankPaise"));
    Map week = get(R + "?from=" + yesterday + "&to=" + today, admin).getBody();
    assertThat(total(week, "openingCashPaise")).isEqualTo(total(y, "openingCashPaise"));
    assertThat(total(week, "closingCashPaise")).isEqualTo(total(after, "closingCashPaise"));
    Map tomorrow = get(R + "?from=" + LocalDate.parse(today).plusDays(1), admin).getBody();
    assertThat(total(tomorrow, "openingCashPaise")).as("today's closing goes to tomorrow's opening").isEqualTo(total(after, "closingCashPaise"));
    assertThat(total(tomorrow, "openingBankPaise")).isEqualTo(total(after, "closingBankPaise"));

    // one day by default, other periods, Excel, and admin only
    assertThat((List) get(R, admin).getBody().get("receipts")).as("today by default").isNotEmpty();
    assertThat(get(R + "?from=" + today + "&to=2000-01-01", admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(((List) get(R + "?from=2001-01-01&to=2001-01-31", admin).getBody().get("receipts"))).isEmpty();
    var xlsx = client().get().uri(R + "/excel?from=" + today).header("Authorization", "Bearer " + admin).retrieve().toEntity(byte[].class);
    assertThat(xlsx.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(new String(xlsx.getBody(), 0, 2)).isEqualTo("PK");
    assertThat(get(R, cashier).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }
}
