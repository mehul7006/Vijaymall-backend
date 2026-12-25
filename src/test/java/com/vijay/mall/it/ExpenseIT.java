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

/** Expenses and heads, the effect on cash and bank balances, and the admin settings for auto-print and WhatsApp bills, against real PostgreSQL. */
@SuppressWarnings({"unchecked", "rawtypes"})
class ExpenseIT extends IntegrationTestBase {
  private static final String CASHIER = "cashier@vijaysupermall.local";

  private String uniq(String p) { return p + " " + UUID.randomUUID().toString().substring(0, 8); }

  private Map newAccount(String admin, String kind) {
    var res = post("/api/v1/admin/money-accounts", admin, Map.of("name", uniq(kind), "kind", kind));
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    return res.getBody();
  }

  private long balanceAfter(String admin, Object accountId) {
    String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
    Map book = get("/api/v1/admin/money-accounts/" + accountId + "/book?from=" + today + "&to=" + today + "&size=50", admin).getBody();
    List<Map> lines = (List<Map>) ((Map) book.get("lines")).get("items");
    return lines.isEmpty() ? ((Number) book.get("openingBalancePaise")).longValue() : ((Number) lines.getLast().get("balancePaise")).longValue();
  }

  @Test void aCashierSeesAndAddsExpensesButOnlyTheAdminCancels() {
    assertThat(get("/api/v1/admin/expenses", token(CASHIER)).getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(post("/api/v1/admin/expense-heads", token(CASHIER), Map.of("name", "X")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(post("/api/v1/admin/expenses/" + UUID.randomUUID() + "/cancel", token(CASHIER), Map.of("reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(get("/api/v1/admin/expense-heads", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test void aCashierNeverSeesOrEntersStaffPayOrAttendance() {
    String admin = adminToken();
    String cashier = token(CASHIER);
    Map cash = newAccount(admin, "CASH");
    Object salary = post("/api/v1/admin/expense-heads", admin, Map.of("name", uniq("Shop SALARY"))).getBody().get("id");
    Object wages = post("/api/v1/admin/expense-heads", admin, Map.of("name", uniq("Wages"))).getBody().get("id");
    Object pagar = post("/api/v1/admin/expense-heads", admin, Map.of("name", uniq("\u0aaa\u0a97\u0abe\u0ab0"))).getBody().get("id");
    Object tea = post("/api/v1/admin/expense-heads", admin, Map.of("name", uniq("Tea"))).getBody().get("id");
    Map worker = post("/api/v1/admin/payroll/staff", admin, Map.of("name", uniq("Worker"), "monthlySalaryPaise", 1_000_000, "joinedOn", "2026-01-01")).getBody();
    Object staffId = worker.containsKey("id") ? worker.get("id") : ((Map) worker.get("staff")).get("id");
    List<Object> hidden = new java.util.ArrayList<>();
    for (Object head : List.of(salary, wages, pagar, tea)) {
      var res = post("/api/v1/admin/expenses", admin, Map.of("headId", head, "amountPaise", 50_000, "moneyAccountId", cash.get("id"), "staffId", staffId));
      assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
      hidden.add(res.getBody().get("id"));
    }
    // no worker chosen: only the head's name tells it is staff pay
    hidden.add(post("/api/v1/admin/expenses", admin, Map.of("headId", wages, "amountPaise", 50_000, "moneyAccountId", cash.get("id"))).getBody().get("id"));
    var own = post("/api/v1/admin/expenses", cashier, Map.of("headId", tea, "amountPaise", 700, "moneyAccountId", cash.get("id")));
    assertThat(own.getStatusCode()).isEqualTo(HttpStatus.CREATED);

    String list = "/api/v1/admin/expenses?moneyAccountId=" + cash.get("id");
    assertThat(get(list, admin).getBody()).containsEntry("totalPaise", 250_700);
    Map seen = get(list, cashier).getBody();
    assertThat(seen).containsEntry("totalPaise", 700);
    assertThat((List<Map>) ((Map) seen.get("expenses")).get("items")).extracting(e -> e.get("id")).containsExactly(own.getBody().get("id"));
    assertThat((List<Map>) seen.get("byHead")).hasSize(1).first().satisfies(h -> assertThat(h).containsEntry("totalPaise", 700));
    assertThat(get(list + "&headId=" + salary, cashier).getBody()).containsEntry("totalPaise", 0);
    for (Object id : hidden) assertThat(get("/api/v1/admin/expenses/" + id, cashier).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(get("/api/v1/admin/expenses/" + own.getBody().get("id"), cashier).getStatusCode()).isEqualTo(HttpStatus.OK);

    for (Object head : List.of(salary, wages, pagar)) {
      assertThat(post("/api/v1/admin/expenses", cashier, Map.of("headId", head, "amountPaise", 100, "moneyAccountId", cash.get("id"))).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
    assertThat(post("/api/v1/admin/expenses", cashier, Map.of("headId", tea, "amountPaise", 100, "moneyAccountId", cash.get("id"), "staffId", staffId)).getStatusCode())
        .isEqualTo(HttpStatus.FORBIDDEN);

    String worked = "/api/v1/admin/payroll/staff";
    for (String path : List.of(worked, worked + "/" + staffId, worked + "/" + staffId + "/attendance?month=2026-12")) {
      assertThat(get(path, cashier).getStatusCode()).as(path).isEqualTo(HttpStatus.FORBIDDEN);
    }
    for (String path : List.of(worked, worked + "/" + staffId + "/salary", worked + "/" + staffId + "/absences", worked + "/" + staffId + "/present")) {
      assertThat(post(path, cashier, Map.of()).getStatusCode()).as(path).isEqualTo(HttpStatus.FORBIDDEN);
    }
  }

  @Test void bankExpenseLowersTheBankBalance_cancelPutsItBack() {
    String admin = adminToken();
    Map bank = newAccount(admin, "BANK");
    assertThat(post("/api/v1/admin/money-accounts/" + bank.get("id") + "/entries", admin, Map.of("direction", "IN", "amountPaise", 1_000_000, "note", "opening")).getStatusCode())
        .isEqualTo(HttpStatus.CREATED);
    assertThat(balanceAfter(admin, bank.get("id"))).isEqualTo(1_000_000);

    var created = post("/api/v1/admin/expense-heads", admin, Map.of("name", uniq("Packing")));
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    var dup = post("/api/v1/admin/expense-heads", admin, Map.of("name", ((String) created.getBody().get("name")).toUpperCase()));
    assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

    var res = post("/api/v1/admin/expenses", admin, Map.of("headId", created.getBody().get("id"), "amountPaise", 250_000, "moneyAccountId", bank.get("id"), "paidTo", "Landlord"));
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(res.getBody()).containsEntry("amountPaise", 250_000).containsEntry("accountKind", "BANK");
    assertThat(balanceAfter(admin, bank.get("id"))).isEqualTo(750_000);

    var list = get("/api/v1/admin/expenses?moneyAccountId=" + bank.get("id"), admin).getBody();
    assertThat(((Number) list.get("totalPaise")).longValue()).isEqualTo(250_000);
    assertThat((List<Map>) list.get("byHead")).hasSize(1);

    var noReason = post("/api/v1/admin/expenses/" + res.getBody().get("id") + "/cancel", admin, Map.of("reason", " "));
    assertThat(noReason.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    var cancelled = post("/api/v1/admin/expenses/" + res.getBody().get("id") + "/cancel", admin, Map.of("reason", "entered twice"));
    assertThat(cancelled.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(cancelled.getBody().get("voidedAt")).isNotNull();
    post("/api/v1/admin/expenses/" + res.getBody().get("id") + "/cancel", admin, Map.of("reason", "again"));
    assertThat(balanceAfter(admin, bank.get("id"))).isEqualTo(1_000_000);
    assertThat(((Number) get("/api/v1/admin/expenses?moneyAccountId=" + bank.get("id"), admin).getBody().get("totalPaise")).longValue()).isZero();
  }

  @Test void cashExpenseLowersTheCashDrawerAndTheSameKeyPaysOnce() {
    String admin = adminToken();
    Map cash = newAccount(admin, "CASH");
    var created = post("/api/v1/admin/expense-heads", admin, Map.of("name", uniq("Tea")));
    Map body = Map.of("headId", created.getBody().get("id"), "amountPaise", 4_000, "moneyAccountId", cash.get("id"));
    String key = UUID.randomUUID().toString();
    var first = call(HttpMethod.POST, "/api/v1/admin/expenses", admin, body, key);
    var again = call(HttpMethod.POST, "/api/v1/admin/expenses", admin, body, key);
    assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(again.getBody().get("id")).isEqualTo(first.getBody().get("id"));
    assertThat(balanceAfter(admin, cash.get("id"))).isEqualTo(-4_000);
    // leave the seeded cash drawer as the only active cash account: other tests rely on it
    assertThat(post("/api/v1/admin/money-accounts/" + cash.get("id") + "/deactivate", admin, Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test void anyActiveAccountButOnlyActiveHeadsAreAccepted() {
    String admin = adminToken();
    var head = post("/api/v1/admin/expense-heads", admin, Map.of("name", uniq("Misc"))).getBody();
    // a gateway, UPI or card machine account can pay too, and its balance drops
    Map gateway = newAccount(admin, "GATEWAY");
    var paid = post("/api/v1/admin/expenses", admin, Map.of("headId", head.get("id"), "amountPaise", 100, "moneyAccountId", gateway.get("id")));
    assertThat(paid.getStatusCode()).as(String.valueOf(paid.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(balanceAfter(admin, gateway.get("id"))).isEqualTo(-100);
    assertThat(post("/api/v1/admin/money-accounts/" + gateway.get("id") + "/deactivate", admin, Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
    // a switched-off account is refused
    assertThat(post("/api/v1/admin/expenses", admin, Map.of("headId", head.get("id"), "amountPaise", 100, "moneyAccountId", gateway.get("id"))).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
    Map bank = newAccount(admin, "BANK");
    assertThat(post("/api/v1/admin/expenses", admin, Map.of("headId", head.get("id"), "amountPaise", 0, "moneyAccountId", bank.get("id"))).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
    var off = call(HttpMethod.PUT, "/api/v1/admin/expense-heads/" + head.get("id"), admin, Map.of("active", false), null);
    assertThat(off.getBody()).containsEntry("active", false);
    assertThat(post("/api/v1/admin/expenses", admin, Map.of("headId", head.get("id"), "amountPaise", 100, "moneyAccountId", bank.get("id"))).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
  }

  @Test void whatsappAndAutoPrintSettingsAreInTheConfigScreenAndShownToTheTill() {
    String admin = adminToken();
    List<Map> groups = (List<Map>) get("/api/v1/admin/config", admin).getBody().get("groups");
    assertThat(groups).anySatisfy(g -> {
      assertThat(g).containsEntry("label", "WhatsApp notifications");
      assertThat((List<Map>) g.get("items")).anySatisfy(i -> assertThat(i).containsEntry("key", "whatsapp.billsEnabled").containsEntry("value", "false"));
    });
    Map shop = get("/api/v1/pos/shop", token(CASHIER)).getBody();
    assertThat(shop).containsEntry("autoPrintPaymentSlip", true).containsEntry("whatsappBillsEnabled", false);

    assertThat(call(HttpMethod.PUT, "/api/v1/admin/config", admin, Map.of("changes", List.of(Map.of("key", "whatsapp.billsEnabled", "value", "true"),
        Map.of("key", "print.autoPaymentSlip", "value", "false"))), null).getStatusCode()).isEqualTo(HttpStatus.OK);
    shop = get("/api/v1/pos/shop", token(CASHIER)).getBody();
    assertThat(shop).containsEntry("autoPrintPaymentSlip", false).containsEntry("whatsappBillsEnabled", true);
    call(HttpMethod.PUT, "/api/v1/admin/config", admin, Map.of("changes", List.of(Map.of("key", "whatsapp.billsEnabled", "value", "false"),
        Map.of("key", "print.autoPaymentSlip", "value", "true"))), null);
  }
}
