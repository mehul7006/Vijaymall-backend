package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Customer and supplier accounts: advances, pending bills, vouchers, cancelling, returns, the money books and who may do what. */
@SuppressWarnings({"unchecked", "rawtypes"})
class PartyAccountsIT extends IntegrationTestBase {
  private static final String P = "/api/v1/admin/parties";
  private String admin;
  private String cashier;
  private String item;

  private void required(boolean on) {
    var r = call(HttpMethod.PUT, "/api/v1/admin/config", admin, Map.of("changes", List.of(Map.of("key", "supplier.detailsRequired", "value", String.valueOf(on)))), null);
    assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
  }

  @BeforeEach
  void setUp() {
    admin = adminToken();
    cashier = token("cashier@vijaysupermall.local");
    required(true);
    String category = jdbc.queryForObject("select id::text from category limit 1", String.class);
    // Rs 100 each, no GST and nothing to round, so the figures below are the plain ones of the shop's examples
    item = (String) ok(post("/api/v1/admin/products", admin, Map.of("categoryId", category, "nameEn", "Party Item " + UUID.randomUUID(), "nameGu", "વસ્તુ",
        "mrpPaise", 10000, "pricePaise", 10000, "unit", "pack", "packSize", "1", "qtyOnHand", 500))).get("id");
  }

  @AfterEach
  void tearDown() {
    required(false);
    jdbc.update("update product set active = false where name_en like 'Party Item %'");
  }

  private static Map ok(ResponseEntity<Map> r) {
    assertThat(r.getStatusCode().is2xxSuccessful()).as(String.valueOf(r.getBody())).isTrue();
    return r.getBody();
  }

  private static void refused(ResponseEntity<Map> r, HttpStatus status, String code) {
    assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(status);
    assertThat(r.getBody()).containsEntry("code", code);
  }

  private static long num(Object o) { return ((Number) o).longValue(); }

  private static String mobile() { return "96" + String.format("%08d", (long) (Math.random() * 100_000_000L)); }

  private static String key() { return UUID.randomUUID().toString(); }

  private Map open(String type, Map<String, Object> more) {
    Map<String, Object> b = new HashMap<>(Map.of("name", type + " " + UUID.randomUUID().toString().substring(0, 8), "mobile", mobile()));
    if ("SUPPLIER".equals(type)) b.put("unregistered", true);
    b.putAll(more);
    return ok(call(HttpMethod.POST, P + "/" + type, admin, b, key()));
  }

  private ResponseEntity<Map> voucher(String who, Map party, String dir, long rupees, String mode, Map<String, Object> more) {
    Map<String, Object> b = new HashMap<>(Map.of("partyType", party.get("type"), "partyId", party.get("id"), "direction", dir, "amountPaise", rupees * 100, "mode", mode));
    b.putAll(more);
    return call(HttpMethod.POST, P + "/vouchers", who, b, key());
  }

  private Map see(Map party) { return ok(get(P + "/" + party.get("type") + "/" + party.get("id"), admin)); }

  private void balance(Map party, String standing, long rupees) {
    Map v = see(party);
    assertThat(v).as(String.valueOf(v)).containsEntry("standing", standing);
    assertThat(num(v.get("amountPaise"))).isEqualTo(rupees * 100);
    // the account's own lines always end at the same balance
    Map l = ok(get(P + "/" + party.get("type") + "/" + party.get("id") + "/ledger", admin));
    assertThat(num(l.get("closingPaise"))).isEqualTo(num(v.get("balancePaise")));
    List<Map> rows = (List<Map>) l.get("rows");
    if (!rows.isEmpty()) assertThat(num(rows.getLast().get("balancePaise"))).isEqualTo(num(v.get("balancePaise")));
    if ("SUPPLIER".equals(party.get("type"))) {
      assertThat(num(ok(get("/api/v1/admin/suppliers/" + party.get("id") + "/statement", admin)).get("closingBalancePaise"))).isEqualTo(-num(v.get("balancePaise")));
    }
  }

  private static Map<String, Object> pay(String mode, long rupees) { return Map.of("mode", mode, "amountPaise", rupees * 100); }

  private ResponseEntity<Map> sell(Map customer, int qty, Map... payments) {
    return call(HttpMethod.POST, "/api/v1/pos/sales", cashier, Map.of("cart", Map.of("items", List.of(Map.of("productId", item, "qty", qty)), "customerMobile", customer.get("mobile")),
        "payments", List.of(payments)), key());
  }

  private Map buy(Map supplier, long rupees, long useAdvance) {
    Map<String, Object> b = new HashMap<>(Map.of("supplierId", supplier.get("id"), "invoiceNo", "INV" + key().substring(0, 6),
        "items", List.of(Map.of("productId", item, "qty", 1, "unitCostPaise", rupees * 100, "gstPercent", 0, "sellingPricePaise", 10000))));
    if (useAdvance > 0) b.put("useAdvancePaise", useAdvance * 100);
    return ok(call(HttpMethod.POST, "/api/v1/admin/purchases", cashier, b, key()));
  }

  private void limit(Map customer, long rupees) {
    ok(call(HttpMethod.PUT, "/api/v1/admin/credit/limit", admin, Map.of("mobile", customer.get("mobile"), "limitPaise", rupees * 100), null));
  }

  private long advance(Map customer) { return num(ok(get("/api/v1/pos/credit/account?mobile=" + customer.get("mobile"), cashier)).get("advancePaise")) / 100; }

  /** Closing cash and bank of today's day book, in paise. */
  private long[] dayBook() {
    Map t = (Map) ok(get("/api/v1/admin/reports/day-book", admin)).get("totals");
    return new long[] {num(t.get("closingCashPaise")), num(t.get("closingBankPaise"))};
  }

  // ---------- the shop's own examples ----------
  @Test
  void advance500AndBill800LeavesRs300ToPayAndTheMoneyIsCountedOnce() {
    Map c = open("CUSTOMER", Map.of());
    long[] before = dayBook();
    ok(voucher(cashier, c, "IN", 500, "CASH", Map.of()));
    balance(c, "CREDITOR", 500);
    refused(sell(c, 8, pay("ADVANCE", 600), pay("CASH", 200)), HttpStatus.UNPROCESSABLE_CONTENT, "ADVANCE_EXCEEDS_AVAILABLE");
    ok(sell(c, 8, pay("ADVANCE", 500), pay("CASH", 300)));
    balance(c, "NIL", 0);
    assertThat(advance(c)).isZero();
    long[] after = dayBook();
    assertThat(after[0] - before[0]).as("500 with the advance and 300 with the bill, not 1300").isEqualTo(80000);
    assertThat(after[1]).isEqualTo(before[1]);
  }

  @Test
  void advance800AndBill500Leaves300() {
    Map c = open("CUSTOMER", Map.of());
    ok(voucher(cashier, c, "IN", 800, "CASH", Map.of()));
    ok(sell(c, 5, pay("ADVANCE", 500)));
    balance(c, "CREDITOR", 300);
    assertThat(advance(c)).isEqualTo(300);
  }

  @Test
  void refunding700OfA500AdvanceAsksFirstThenMakesADebtorOf200() {
    Map c = open("CUSTOMER", Map.of());
    ok(voucher(cashier, c, "IN", 500, "CASH", Map.of()));
    var asked = voucher(admin, c, "OUT", 700, "CASH", Map.of());
    refused(asked, HttpStatus.CONFLICT, "EXCEEDS_BALANCE");
    assertThat(asked.getBody().get("message")).isEqualTo("You are paying Rs 200.00 more than the balance. Continue?");
    balance(c, "CREDITOR", 500);
    ok(voucher(admin, c, "OUT", 700, "CASH", Map.of("confirmExcess", true)));
    balance(c, "DEBTOR", 200);
  }

  @Test
  void paying12000On10000MakesTheSupplierADebtorAndTheNextBillOf5000Needs3000() {
    Map s = open("SUPPLIER", Map.of());
    long[] before = dayBook();
    Map first = buy(s, 10000, 0);
    balance(s, "CREDITOR", 10000);
    Map<String, Object> bills = Map.of("bills", List.of(Map.of("billId", first.get("id"))));
    refused(voucher(admin, s, "OUT", 12000, "CASH", bills), HttpStatus.CONFLICT, "EXCEEDS_BALANCE");
    Map<String, Object> sure = new HashMap<>(bills);
    sure.put("confirmExcess", true);
    ok(voucher(admin, s, "OUT", 12000, "CASH", sure));
    balance(s, "DEBTOR", 2000);
    assertThat(ok(get("/api/v1/admin/purchases/" + first.get("id"), admin))).containsEntry("paymentStatus", "PAID");
    Map second = buy(s, 5000, 2000);
    assertThat(num(second.get("duePaise"))).isEqualTo(300000);
    balance(s, "CREDITOR", 3000);
    assertThat(before[0] - dayBook()[0]).as("only the 12,000 left the cash box").isEqualTo(1200000);
  }

  // ---------- bills, cancelling, returns ----------
  @Test
  void chosenBillsArePaidTheExtraStaysAsAdvanceAndCancellingPutsAllBack() {
    Map c = open("CUSTOMER", Map.of());
    limit(c, 5000);
    ok(sell(c, 3, pay("CREDIT", 300)));
    Map second = ok(sell(c, 4, pay("CREDIT", 400)));
    ok(sell(c, 1, pay("CREDIT", 100)));
    balance(c, "DEBTOR", 800);
    long[] before = dayBook();
    Map v = ok(voucher(cashier, c, "IN", 1000, "CASH", Map.of("bills", List.of(Map.of("billId", second.get("id"))))));
    assertThat(num(v.get("onAccountPaise"))).isEqualTo(60000);
    List<Map<String, Object>> left = getList(P + "/CUSTOMER/" + c.get("id") + "/pending-bills", admin);
    assertThat(left).extracting(b -> num(b.get("pendingPaise"))).containsExactly(30000L, 10000L);
    balance(c, "CREDITOR", 200);

    String id = (String) ((Map) v.get("voucher")).get("id");
    assertThat(post(P + "/vouchers/" + id + "/cancel", cashier, Map.of("reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(post(P + "/vouchers/" + id + "/cancel", admin, Map.of("reason", " ")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    ok(post(P + "/vouchers/" + id + "/cancel", admin, Map.of("reason", "wrong customer")));
    refused(post(P + "/vouchers/" + id + "/cancel", admin, Map.of("reason", "again")), HttpStatus.CONFLICT, "ALREADY_CANCELLED");
    balance(c, "DEBTOR", 800);
    assertThat(getList(P + "/CUSTOMER/" + c.get("id") + "/pending-bills", admin)).extracting(b -> num(b.get("pendingPaise"))).containsExactly(30000L, 40000L, 10000L);
    assertThat(dayBook()).containsExactly(before);
    assertThat(jdbc.queryForObject("select count(*) from party_voucher where id = ?::uuid or reversal_of = ?::uuid", Long.class, id, id)).isEqualTo(2);
  }

  @Test
  void theOldRepaymentScreenPaysTheOldestBillsFirst() {
    Map c = open("CUSTOMER", Map.of());
    limit(c, 5000);
    ok(sell(c, 3, pay("CREDIT", 300)));
    ok(sell(c, 4, pay("CREDIT", 400)));
    ok(call(HttpMethod.POST, "/api/v1/pos/credit/payments", cashier, Map.of("customerMobile", c.get("mobile"), "payments", List.of(pay("CASH", 350))), key()));
    assertThat(getList(P + "/CUSTOMER/" + c.get("id") + "/pending-bills", admin)).extracting(b -> num(b.get("pendingPaise"))).containsExactly(35000L);
    balance(c, "DEBTOR", 350);
  }

  @Test
  void cancellingASupplierPaymentOpensItsBillAgain() {
    Map s = open("SUPPLIER", Map.of());
    Map p = buy(s, 1000, 0);
    Map v = ok(voucher(admin, s, "OUT", 1500, "CASH", Map.of("confirmExcess", true, "bills", List.of(Map.of("billId", p.get("id"))))));
    buy(s, 700, 500);
    balance(s, "CREDITOR", 200);
    ok(post(P + "/vouchers/" + ((Map) v.get("voucher")).get("id") + "/cancel", admin, Map.of("reason", "cheque bounced")));
    balance(s, "CREDITOR", 1700);
    Map again = ok(get("/api/v1/admin/purchases/" + p.get("id"), admin));
    assertThat(num(again.get("duePaise"))).isEqualTo(100000);
    assertThat((List) again.get("payments")).isEmpty();
  }

  @Test
  void aReturnCanStayAsAdvanceAndABillPaidFromAdvanceGoesBackToIt() {
    Map c = open("CUSTOMER", Map.of());
    long[] before = dayBook();
    Map sale = ok(sell(c, 5, pay("CASH", 500)));
    Object line = ((List<Map>) sale.get("items")).getFirst().get("id");
    ok(call(HttpMethod.POST, "/api/v1/pos/sales/" + sale.get("id") + "/returns", cashier,
        Map.of("items", List.of(Map.of("saleItemId", line, "qty", 2)), "reason", "size", "refundMode", "ADVANCE"), key()));
    balance(c, "CREDITOR", 200);
    assertThat(dayBook()[0] - before[0]).as("no cash went out").isEqualTo(50000);
    Map next = ok(sell(c, 2, pay("ADVANCE", 200)));
    balance(c, "NIL", 0);
    ok(call(HttpMethod.POST, "/api/v1/pos/sales/" + next.get("id") + "/returns", cashier,
        Map.of("items", List.of(Map.of("saleItemId", ((List<Map>) next.get("items")).getFirst().get("id"), "qty", 1)), "reason", "size"), key()));
    balance(c, "CREDITOR", 100);
    assertThat(dayBook()[0] - before[0]).isEqualTo(50000);
  }

  @Test
  void aSupplierReturnGoesOnTheAccountAndMoneyBackClearsIt() {
    Map s = open("SUPPLIER", Map.of());
    Map p = buy(s, 900, 0);
    ok(voucher(admin, s, "OUT", 900, "CASH", Map.of("bills", List.of(Map.of("billId", p.get("id"))))));
    ok(call(HttpMethod.POST, "/api/v1/admin/purchases/" + p.get("id") + "/returns", cashier,
        Map.of("reason", "damaged", "items", List.of(Map.of("purchaseItemId", ((List<Map>) p.get("items")).getFirst().get("id"), "qty", 1))), key()));
    balance(s, "DEBTOR", 900);
    ok(voucher(cashier, s, "IN", 900, "CASH", Map.of()));
    balance(s, "NIL", 0);
    assertThat(num(ok(get("/api/v1/admin/suppliers/" + s.get("id"), admin)).get("creditPaise"))).as("credit cannot be used again").isZero();
  }

  // ---------- books ----------
  @Test
  void aBankReceiptShowsInTheBankStatementTheDayBookAndTheDailyReport() {
    Map bank = ok(post("/api/v1/admin/money-accounts", admin, Map.of("name", "Party Bank " + key(), "kind", "BANK")));
    Map c = open("CUSTOMER", Map.of());
    long[] before = dayBook();
    Map v = ok(voucher(cashier, c, "IN", 250, "NEFT", Map.of("moneyAccountId", bank.get("id"), "reference", "UTR9")));
    assertThat(dayBook()[1] - before[1]).isEqualTo(25000);
    String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
    List<Map> book = (List<Map>) ((Map) ok(get("/api/v1/admin/money-accounts/" + bank.get("id") + "/book?from=" + today + "&to=" + today, admin)).get("lines")).get("items");
    assertThat(book.toString()).contains("Received from " + c.get("name"));
    Map x = (Map) v.get("voucher");
    assertThat(((List<Map>) ok(get(P + "/daily", cashier)).get("rows"))).anyMatch(m -> x.get("voucherNo").equals(m.get("refNo")));
    assertThat((String) ok(get(P + "/vouchers/" + x.get("id") + "/receipt?width=32", cashier)).get("text")).contains("RECEIPT VOUCHER", "250.00 Cr");
    ok(get("/api/v1/admin/reports/financials", admin));
    jdbc.update("update money_account set active = false where id = ?::uuid", bank.get("id"));
  }

  @Test
  void drawerCashOfAShiftFollowsVouchers() {
    Map c = open("CUSTOMER", Map.of());
    String day = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
    ok(voucher(cashier, c, "IN", 70, "CASH", Map.of("note", "drawer")));
    assertThat(ok(get("/api/v1/pos/reports/day-close?date=" + day, admin)).toString()).contains("Received from " + c.get("name"));
  }

  // ---------- opening accounts ----------
  @Test
  void openingBalancesListsAndDuplicates() {
    Map old = open("CUSTOMER", Map.of("openingPaise", 40000, "openingSide", "DEBTOR"));
    balance(old, "DEBTOR", 400);
    Map s = open("SUPPLIER", Map.of("openingPaise", 90000, "openingSide", "CREDITOR", "unregistered", false, "gstin", gstin()));
    balance(s, "CREDITOR", 900);
    refused(post(P + "/CUSTOMER/" + old.get("id") + "/opening", admin, Map.of("amountPaise", 100, "side", "DEBTOR")), HttpStatus.CONFLICT, "OPENING_EXISTS");
    assertThat(((List<Map>) ok(get(P + "?standing=DEBTOR&q=" + old.get("mobile"), cashier)).get("items"))).hasSize(1);
    assertThat(((List<Map>) ok(get(P + "?standing=CREDITOR&q=" + old.get("mobile"), cashier)).get("items"))).isEmpty();

    refused(post(P + "/CUSTOMER", cashier, Map.of("name", "Other", "mobile", old.get("mobile"))), HttpStatus.CONFLICT, "CUSTOMER_MOBILE_EXISTS");
    refused(post(P + "/SUPPLIER", cashier, Map.of("name", "S " + key(), "mobile", "+91 " + s.get("mobile"), "unregistered", true)), HttpStatus.CONFLICT, "SUPPLIER_MOBILE_EXISTS");
    refused(post(P + "/SUPPLIER", cashier, Map.of("name", "S " + key(), "mobile", mobile(), "gstin", s.get("gstin"))), HttpStatus.CONFLICT, "SUPPLIER_GSTIN_EXISTS");
    for (Map bad : List.of(Map.of("name", "S " + key(), "mobile", mobile()), Map.of("name", "S " + key(), "mobile", "12345", "unregistered", true),
        Map.of("name", "S " + key(), "mobile", mobile(), "gstin", "24ABC"), Map.of("mobile", mobile(), "unregistered", true))) {
      assertThat(post(P + "/SUPPLIER", cashier, bad).getStatusCode()).as(String.valueOf(bad)).isEqualTo(HttpStatus.BAD_REQUEST);
    }
    assertThat(post(P + "/CUSTOMER", cashier, Map.of("name", "No number")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }

  private static String gstin() { return "24ABCDE" + String.format("%04d", (int) (Math.random() * 10000)) + (char) ('A' + (int) (Math.random() * 26)) + "1Z" + (int) (Math.random() * 10); }

  @Test
  void anOldSupplierWithoutDetailsIsAskedForThemAtTheNextPurchase() {
    required(false);
    Map old = ok(post("/api/v1/admin/suppliers", admin, Map.of("name", "Old " + key())));
    required(true);
    Map<String, Object> b = Map.of("supplierId", old.get("id"), "items", List.of(Map.of("productId", item, "qty", 1, "unitCostPaise", 100, "gstPercent", 0, "sellingPricePaise", 10000)));
    var r = call(HttpMethod.POST, "/api/v1/admin/purchases", cashier, b, key());
    refused(r, HttpStatus.UNPROCESSABLE_CONTENT, "SUPPLIER_DETAILS_NEEDED");
    ok(call(HttpMethod.PUT, "/api/v1/admin/suppliers/" + old.get("id"), cashier, Map.of("name", old.get("name"), "phone", mobile(), "unregistered", true), null));
    ok(call(HttpMethod.POST, "/api/v1/admin/purchases", cashier, b, key()));
  }

  // ---------- safety ----------
  @Test
  void theSameRequestTwiceAndTwoTillsAtOnceNeverUseTheSameMoneyTwice() throws Exception {
    Map c = open("CUSTOMER", Map.of());
    Map<String, Object> b = Map.of("partyType", "CUSTOMER", "partyId", c.get("id"), "direction", "IN", "amountPaise", 50000, "mode", "CASH");
    String k = key();
    Map one = ok(call(HttpMethod.POST, P + "/vouchers", cashier, b, k)), two = ok(call(HttpMethod.POST, P + "/vouchers", cashier, b, k));
    assertThat(((Map) one.get("voucher")).get("id")).isEqualTo(((Map) two.get("voucher")).get("id"));
    balance(c, "CREDITOR", 500);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var tries = new ArrayList<java.util.concurrent.Future<Integer>>();
      for (int i = 0; i < 4; i++) tries.add(pool.submit(() -> sell(c, 5, pay("ADVANCE", 500)).getStatusCode().value()));
      int sold = 0;
      for (var f : tries) if (f.get() == 201) sold++;
      assertThat(sold).isEqualTo(1);
    }
    balance(c, "NIL", 0);
  }

  @Test
  void aCashierGetsTheirFiveJobsAndNothingElse() {
    Map c = open("CUSTOMER", Map.of());
    ok(voucher(cashier, c, "OUT", 10, "CASH", Map.of("confirmExcess", true)));
    refused(post(P + "/CUSTOMER", cashier, Map.of("name", "X", "mobile", mobile(), "openingPaise", 100, "openingSide", "CREDITOR")), HttpStatus.FORBIDDEN, "ADMIN_ONLY");
    for (String may : List.of("/purchases", "/suppliers", "/expenses", "/expense-heads", "/products", "/products/" + item + "/pos", "/categories", "/units",
        "/stock-movements", "/stock/low", "/variants/" + item + "/lots", "/label-templates", "/orders", "/parties/totals", "/parties/pending-bills", "/parties/setup")) {
      assertThat(get("/api/v1/admin" + may, cashier).getStatusCode()).as(may).isEqualTo(HttpStatus.OK);
    }
    assertThat(call(HttpMethod.PATCH, "/api/v1/admin/products/" + item, cashier, Map.of("pricePaise", 9900), null).getStatusCode()).isEqualTo(HttpStatus.OK);
    for (String not : List.of("/dashboard", "/reports/day-book", "/reports/financials", "/reports/summary", "/money-accounts", "/settlements", "/staff", "/config", "/customers",
        "/credit/accounts", "/audit-log", "/payroll/register", "/shop-settings", "/flash-sales", "/coin-rules", "/expenses/export", "/stock/valuation", "/reports/margin")) {
      assertThat(get("/api/v1/admin" + not, cashier).getStatusCode()).as(not).isEqualTo(HttpStatus.FORBIDDEN);
    }
    assertThat(call(HttpMethod.DELETE, "/api/v1/admin/products/" + item, cashier, null, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(post("/api/v1/admin/expenses/" + UUID.randomUUID() + "/cancel", cashier, Map.of("reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(post("/api/v1/admin/purchases/" + UUID.randomUUID() + "/payments", cashier, Map.of()).getStatusCode()).as("allowed, but nothing was sent").isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(post(P + "/CUSTOMER/" + c.get("id") + "/adjust", cashier, Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(get(P, token(freshEmail())).getStatusCode()).as("a customer").isEqualTo(HttpStatus.FORBIDDEN);
  }
}
