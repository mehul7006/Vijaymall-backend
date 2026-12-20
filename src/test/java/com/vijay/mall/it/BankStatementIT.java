package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** The bank statement (passbook), a day's opening balance in the bank book and in the day book, entry categories and "straight to bank" UPI. */
@SuppressWarnings({"unchecked", "rawtypes"})
class BankStatementIT extends IntegrationTestBase {
  private static final String CASHIER = "cashier@vijaysupermall.local";
  private static final String ACC = "/api/v1/admin/money-accounts";

  private String uniq(String p) { return p + " " + UUID.randomUUID().toString().substring(0, 8); }

  private LocalDate today() { return LocalDate.now(ZoneId.of("Asia/Kolkata")); }

  private String account(String admin, String kind, Object settlesTo) {
    Map<String, Object> body = new HashMap<>(Map.of("name", uniq(kind), "kind", kind, "provider", "manual", "identifier", "9876"));
    if (settlesTo != null) body.put("settlesToAccountId", settlesTo);
    var res = call(HttpMethod.POST, ACC, admin, body, null);
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
    return (String) res.getBody().get("id");
  }

  private Map entry(String admin, String acc, String dir, long amt, String note, String category) {
    Map<String, Object> b = new HashMap<>(Map.of("direction", dir, "amountPaise", amt, "note", note));
    if (category != null) b.put("category", category);
    var res = call(HttpMethod.POST, ACC + "/" + acc + "/entries", admin, b, null);
    return Map.of("status", res.getStatusCode().value(), "body", res.getBody() == null ? Map.of() : res.getBody());
  }

  private Map statement(String admin, String acc, LocalDate f, LocalDate t) {
    var res = get(ACC + "/" + acc + "/statement?from=" + f + "&to=" + t, admin);
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.OK);
    return res.getBody();
  }

  private org.springframework.http.ResponseEntity<byte[]> download(String url, String token) {
    return client().get().uri(url).header("Authorization", "Bearer " + token).exchange((req, res) ->
        org.springframework.http.ResponseEntity.status(res.getStatusCode()).headers(res.getHeaders()).body(res.getBody().readAllBytes()));
  }

  private long n(Object o) { return ((Number) o).longValue(); }

  private Object riceId() {
    List<Map<String, Object>> items = (List<Map<String, Object>>) get("/api/v1/products?size=50&includeOutOfStock=true", token(CASHIER)).getBody().get("items");
    return items.stream().filter(p -> "Basmati Rice".equals(p.get("nameEn")) && "1 kg".equals(p.get("packSize"))).findFirst().orElseThrow().get("id");
  }

  @Test void statementOpeningCategoriesAndStraightToBank() {
    String admin = adminToken();
    LocalDate today = today(), yesterday = today.minusDays(1);
    String bank = account(admin, "BANK", null);

    // a fresh bank: today opens at 0; set today's opening to the passbook figure
    Map s0 = statement(admin, bank, today, today);
    assertThat(n(s0.get("openingPaise"))).isZero();
    var set = call(HttpMethod.POST, ACC + "/" + bank + "/opening-balance", admin, Map.of("balancePaise", 5_000_00, "note", "as per passbook"), null);
    assertThat(set.getStatusCode()).as(String.valueOf(set.getBody())).isEqualTo(HttpStatus.OK);
    assertThat(n(set.getBody().get("beforePaise"))).isZero();
    assertThat(n(set.getBody().get("afterPaise"))).isEqualTo(5_000_00);
    // the same figure again changes nothing
    assertThat(call(HttpMethod.POST, ACC + "/" + bank + "/opening-balance", admin, Map.of("balancePaise", 5_000_00), null).getBody().get("entry")).isNull();
    assertThat(call(HttpMethod.POST, ACC + "/" + bank + "/opening-balance", admin, Map.of("date", today.plusDays(1).toString(), "balancePaise", 1), null)
        .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

    // categorized entries: bank charges go out, interest comes in; the wrong way round is refused
    assertThat(entry(admin, bank, "OUT", 118_00, "SMS charges", "BANK_CHARGE").get("status")).isEqualTo(201);
    assertThat(entry(admin, bank, "IN", 250_00, "", "INTEREST").get("status")).isEqualTo(201);
    assertThat(entry(admin, bank, "IN", 100, "", "BANK_CHARGE").get("status")).isEqualTo(400);
    assertThat(entry(admin, bank, "IN", 100, "", "LOTTERY").get("status")).isEqualTo(400);

    // a UPI QR paid straight into this bank: its counter receipts show in the bank, the QR's own book stays at zero
    String qr = account(admin, "UPI", bank);
    assertThat(call(HttpMethod.POST, ACC + "/" + bank + "/direct-to-bank", admin, Map.of("on", true), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    String loneQr = account(admin, "UPI", null);
    assertThat(call(HttpMethod.POST, ACC + "/" + loneQr + "/direct-to-bank", admin, Map.of("on", true), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    var on = call(HttpMethod.POST, ACC + "/" + qr + "/direct-to-bank", admin, Map.of("on", true), null);
    assertThat(on.getBody()).containsEntry("directToBank", true);
    restock("Basmati Rice", 5);
    var sale = call(HttpMethod.POST, "/api/v1/pos/sales", token(CASHIER), Map.of("cart", Map.of("items", List.of(Map.of("productId", riceId(), "qty", 1))),
        "payments", List.of(Map.of("mode", "UPI", "amountPaise", 12500, "reference", "UTR-SB1", "moneyAccountId", qr))), UUID.randomUUID().toString());
    assertThat(sale.getStatusCode()).as(String.valueOf(sale.getBody())).isEqualTo(HttpStatus.CREATED);
    long billTotal = n(sale.getBody().get("totalPaise"));

    Map s = statement(admin, bank, yesterday, today);
    List<Map> days = (List<Map>) s.get("days");
    assertThat(days).hasSize(2);
    // the correction sits at the very end of yesterday, so yesterday closes at the passbook figure and today opens with it
    assertThat(n(days.get(0).get("closingPaise"))).isEqualTo(5_000_00);
    assertThat(n(days.get(1).get("openingPaise"))).isEqualTo(5_000_00);
    List<Map> lines = (List<Map>) days.get(1).get("lines");
    assertThat(lines).extracting(l -> (String) l.get("particulars")).anyMatch(p -> p.startsWith("Bank charges - SMS charges"))
        .anyMatch(p -> p.startsWith("Interest received")).anyMatch(p -> p.contains("Counter UPI") && p.contains("(UPI"));
    long expected = 5_000_00 - 118_00 + 250_00 + billTotal;
    assertThat(n(days.get(1).get("closingPaise"))).isEqualTo(expected);
    assertThat(n(s.get("closingPaise"))).isEqualTo(expected);
    assertThat(n(lines.get(lines.size() - 1).get("balancePaise"))).isEqualTo(expected);
    assertThat(n(statement(admin, qr, today, today).get("closingPaise"))).as("the QR's money moved to the bank").isZero();

    // switched off: the receipt stays on the QR, no longer in the bank
    call(HttpMethod.POST, ACC + "/" + qr + "/direct-to-bank", admin, Map.of("on", false), null);
    assertThat(n(statement(admin, bank, today, today).get("closingPaise"))).isEqualTo(expected - billTotal);
    assertThat(n(statement(admin, qr, today, today).get("closingPaise"))).isEqualTo(billTotal);

    // the statement downloads as PDF and Excel; bad ranges are refused; admin only
    var pdf = download(ACC + "/" + bank + "/statement/export?from=" + yesterday + "&to=" + today + "&format=pdf", admin);
    assertThat(new String(pdf.getBody(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
    var xlsx = download(ACC + "/" + bank + "/statement/export?format=xlsx", admin);
    assertThat(new String(xlsx.getBody(), 0, 2, StandardCharsets.ISO_8859_1)).isEqualTo("PK");
    assertThat(get(ACC + "/" + bank + "/statement?from=" + today + "&to=" + yesterday, admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get(ACC + "/" + bank + "/statement?from=2024-01-01&to=" + today, admin).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(get(ACC + "/" + bank + "/statement", token(CASHIER)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test void theDayBookOpeningCanBeSetToTheRealCashAndBank() {
    String admin = adminToken();
    LocalDate today = today();
    String bank = account(admin, "BANK", null);
    Map before = (Map) get("/api/v1/admin/reports/day-book", admin).getBody().get("totals");
    long cash0 = n(before.get("openingCashPaise")), bank0 = n(before.get("openingBankPaise"));

    var res = call(HttpMethod.POST, "/api/v1/admin/reports/day-book/opening", admin,
        Map.of("cashPaise", cash0 + 1_500_00, "bankPaise", bank0 - 700_00, "bankAccountId", bank, "note", "counted"), null);
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.OK);
    Map t = (Map) res.getBody().get("totals");
    assertThat(n(t.get("openingCashPaise"))).isEqualTo(cash0 + 1_500_00);
    assertThat(n(t.get("openingBankPaise"))).isEqualTo(bank0 - 700_00);

    // yesterday closes where today opens, and shows the change as its own lines
    Map y = get("/api/v1/admin/reports/day-book?from=" + today.minusDays(1) + "&to=" + today.minusDays(1), admin).getBody();
    Map yt = (Map) y.get("totals");
    assertThat(n(yt.get("closingCashPaise"))).isEqualTo(cash0 + 1_500_00);
    assertThat(n(yt.get("closingBankPaise"))).isEqualTo(bank0 - 700_00);
    assertThat((List<Map>) y.get("receipts")).anyMatch(l -> "BALANCE_CORRECTION".equals(l.get("kind")) && n(l.get("cashPaise")) == 1_500_00);
    assertThat((List<Map>) y.get("payments")).anyMatch(l -> "BALANCE_CORRECTION".equals(l.get("kind")) && n(l.get("bankPaise")) == 700_00);

    // only the cash figure: the bank stays; a future day and a non-bank account are refused; admin only
    var cashOnly = call(HttpMethod.POST, "/api/v1/admin/reports/day-book/opening", admin, Map.of("cashPaise", cash0), null);
    assertThat(n(((Map) cashOnly.getBody().get("totals")).get("openingCashPaise"))).isEqualTo(cash0);
    assertThat(n(((Map) cashOnly.getBody().get("totals")).get("openingBankPaise"))).isEqualTo(bank0 - 700_00);
    assertThat(call(HttpMethod.POST, "/api/v1/admin/reports/day-book/opening", admin, Map.of("date", today.plusDays(1).toString(), "cashPaise", 0), null)
        .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    String qr = account(admin, "UPI", null);
    assertThat(call(HttpMethod.POST, "/api/v1/admin/reports/day-book/opening", admin, Map.of("bankPaise", 1, "bankAccountId", qr), null)
        .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(call(HttpMethod.POST, "/api/v1/admin/reports/day-book/opening", token(CASHIER), Map.of("cashPaise", 0), null)
        .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

    // put the bank back, and switch the test bank off so other tests see the shop as before
    call(HttpMethod.POST, "/api/v1/admin/reports/day-book/opening", admin, Map.of("bankPaise", bank0, "bankAccountId", bank), null);
    post(ACC + "/" + bank + "/deactivate", admin, null);
  }

  @Test void allBankMoneyMatchesTheBankSideOfTheDayBook() {
    String admin = adminToken();
    LocalDate today = today();
    // UPI on a QR that is NOT switched to "straight to bank", and a card payment: both are bank money in the day book
    String qr = account(admin, "UPI", null);
    restock("Basmati Rice", 5);
    var sale = call(HttpMethod.POST, "/api/v1/pos/sales", token(CASHIER), Map.of("cart", Map.of("items", List.of(Map.of("productId", riceId(), "qty", 2))),
        "payments", List.of(Map.of("mode", "UPI", "amountPaise", 12500, "reference", "UTR-ALL1", "moneyAccountId", qr),
            Map.of("mode", "CASH", "amountPaise", 12500))), UUID.randomUUID().toString());
    assertThat(sale.getStatusCode()).as(String.valueOf(sale.getBody())).isEqualTo(HttpStatus.CREATED);
    String invoice = (String) sale.getBody().get("invoiceNo");

    Map dayBook = get("/api/v1/admin/reports/day-book?from=" + today.minusDays(2) + "&to=" + today, admin).getBody();
    Map t = (Map) dayBook.get("totals");
    var res = get("/api/v1/admin/reports/day-book/bank-statement?from=" + today.minusDays(2) + "&to=" + today, admin);
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.OK);
    Map s = res.getBody();
    assertThat(n(s.get("openingPaise"))).isEqualTo(n(t.get("openingBankPaise")));
    assertThat(n(s.get("creditPaise"))).isEqualTo(n(t.get("receivedBankPaise")));
    assertThat(n(s.get("debitPaise"))).isEqualTo(n(t.get("paidBankPaise")));
    assertThat(n(s.get("closingPaise"))).isEqualTo(n(t.get("closingBankPaise")));
    List<Map> days = (List<Map>) s.get("days");
    assertThat(days).hasSize(3);
    List<Map> lines = (List<Map>) days.get(2).get("lines");
    assertThat(lines).anyMatch(l -> ((String) l.get("particulars")).contains(invoice) && n(l.get("creditPaise")) == 12500);
    for (int i = 1; i < days.size(); i++) assertThat(n(days.get(i).get("openingPaise"))).isEqualTo(n(days.get(i - 1).get("closingPaise")));

    var pdf = download("/api/v1/admin/reports/day-book/bank-statement/export?format=pdf", admin);
    assertThat(new String(pdf.getBody(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
    assertThat(get("/api/v1/admin/reports/day-book/bank-statement", token(CASHIER)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }
}
