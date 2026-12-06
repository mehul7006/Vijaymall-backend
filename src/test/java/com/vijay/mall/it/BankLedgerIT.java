package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** Supplier payments by cheque, NEFT, RTGS, IMPS and UPI debit the chosen bank account's ledger; cash goes to the cash ledger only. */
@SuppressWarnings({"unchecked", "rawtypes"})
class BankLedgerIT extends IntegrationTestBase {
  private static final String P = "/api/v1/admin/purchases";

  private Map bank(String admin, String name, long opening) {
    var res = post("/api/v1/admin/money-accounts", admin, Map.of("name", name + " " + UUID.randomUUID().toString().substring(0, 6), "kind", "BANK"));
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(post("/api/v1/admin/money-accounts/" + res.getBody().get("id") + "/entries", admin, Map.of("direction", "IN", "amountPaise", opening, "note", "Opening balance"))
        .getStatusCode()).isEqualTo(HttpStatus.CREATED);
    return res.getBody();
  }

  private List<Map> lines(String admin, Object account) {
    String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
    Map book = get("/api/v1/admin/money-accounts/" + account + "/book?from=" + today + "&to=" + today + "&size=50", admin).getBody();
    return (List<Map>) ((Map) book.get("lines")).get("items");
  }

  private long balance(String admin, Object account) { return ((Number) lines(admin, account).getLast().get("balancePaise")).longValue(); }

  private Object newPurchase(String admin) {
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    var prod = post("/api/v1/admin/products", admin, Map.of("categoryId", category, "nameEn", "Ledger item " + UUID.randomUUID(), "nameGu", "વસ્તુ",
        "mrpPaise", 20000, "pricePaise", 18000, "unit", "pack", "packSize", "1 kg", "qtyOnHand", 0));
    assertThat(prod.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    jdbc.update("insert into product_pos (product_id, gst_percent, hsn, updated_at) values (?::uuid, ?, ?, now())", prod.getBody().get("id"), 0, "1234");
    var res = call(HttpMethod.POST, P, admin, Map.of("supplierName", "Ledger Supplier " + UUID.randomUUID().toString().substring(0, 6),
        "items", List.of(Map.of("productId", prod.getBody().get("id"), "qty", 10, "unitCostPaise", 1000))), UUID.randomUUID().toString());
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
    return res.getBody().get("id");
  }

  private org.springframework.http.ResponseEntity<Map> pay(String admin, Object purchase, long amount, String mode, String ref, Object account) {
    java.util.HashMap<String, Object> body = new java.util.HashMap<>(Map.of("amountPaise", amount, "mode", mode, "reference", ref));
    if (account != null) body.put("moneyAccountId", account);
    return call(HttpMethod.POST, P + "/" + purchase + "/payments", admin, body, UUID.randomUUID().toString());
  }

  @Test void chequeNeftAndUpiDebitOnlyTheChosenBankAndCashStaysInTheCashLedger() {
    String admin = adminToken();
    call(HttpMethod.PUT, "/api/v1/admin/config", admin, Map.of("changes", List.of(Map.of("key", "bank.requireAccount", "value", "true"))), null);
    try {
      Map hdfc = bank(admin, "HDFC", 1_000_000);
      Map sbi = bank(admin, "SBI", 500_000);
      Object purchase = newPurchase(admin);

      // with several bank accounts the payment must say which one
      var unchosen = pay(admin, purchase, 3000, "CHEQUE", "000123", null);
      assertThat(unchosen.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

      assertThat(pay(admin, purchase, 3000, "CHEQUE", "000123", hdfc.get("id")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
      assertThat(pay(admin, purchase, 2000, "NEFT", "UTR998877", sbi.get("id")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
      assertThat(pay(admin, purchase, 1000, "RTGS", "UTR555", hdfc.get("id")).getStatusCode()).isEqualTo(HttpStatus.CREATED);

      // each bank's ledger shows only its own debits, with the reference, and the balance follows
      List<Map> hdfcLines = lines(admin, hdfc.get("id"));
      assertThat(hdfcLines).anySatisfy(l -> assertThat(l).containsEntry("direction", "OUT").containsEntry("amountPaise", 3000).containsEntry("sourceType", "SUPPLIER_PAYMENT"));
      assertThat((String) hdfcLines.stream().filter(l -> ((Number) l.get("amountPaise")).longValue() == 3000).findFirst().orElseThrow().get("description"))
          .contains("CHEQUE").contains("000123");
      assertThat(balance(admin, hdfc.get("id"))).isEqualTo(1_000_000 - 3000 - 1000);
      assertThat(balance(admin, sbi.get("id"))).isEqualTo(500_000 - 2000);

      // cash goes to the cash ledger, never to a bank
      Object cash = ((List<Map>) get("/api/v1/admin/money-accounts?kind=CASH&active=true", admin).getBody().get("items")).getFirst().get("id");
      var cashPay = pay(admin, purchase, 500, "CASH", "", null);
      assertThat(cashPay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
      assertThat((List<Map>) cashPay.getBody().get("payments")).anySatisfy(p -> assertThat(p).containsEntry("mode", "CASH").containsEntry("moneyAccountId", cash));
      assertThat(lines(admin, cash)).anySatisfy(l -> assertThat(l).containsEntry("sourceType", "SUPPLIER_PAYMENT").containsEntry("amountPaise", 500));
      assertThat(balance(admin, hdfc.get("id"))).isEqualTo(1_000_000 - 4000);

      // wrong kind of account for the mode is refused
      assertThat(pay(admin, purchase, 100, "CASH", "", hdfc.get("id")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
      assertThat(pay(admin, purchase, 100, "UPI", "u", cash).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
      assertThat(pay(admin, purchase, 100, "IMPS", "x", UUID.randomUUID()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    } finally {
      call(HttpMethod.PUT, "/api/v1/admin/config", admin, Map.of("changes", List.of(Map.of("key", "bank.requireAccount", "value", "false"))), null);
    }
  }
}
