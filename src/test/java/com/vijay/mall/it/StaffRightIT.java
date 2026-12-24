package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.common.security.StaffRight;
import com.vijay.mall.support.IntegrationTestBase;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** The admin gives and takes away what a cashier may do; the server refuses the rest from the next request on. */
@SuppressWarnings({"unchecked", "rawtypes"})
class StaffRightIT extends IntegrationTestBase {
  private static final String A = "/api/v1/admin", RIGHTS = A + "/staff-rights", MINE = "/api/v1/me/staff-rights";
  @Autowired private List<RequestMappingHandlerMapping> mappings;
  private String admin, cashier;
  private Object id;

  @BeforeEach
  void newCashier() {
    admin = adminToken();
    String mail = "till-" + UUID.randomUUID() + "@example.com";
    var made = post(A + "/staff", admin, Map.of("email", mail, "name", "Till"));
    assertThat(made.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    id = made.getBody().get("id");
    cashier = token(mail);
  }

  private void give(List<String> rights) {
    assertThat(call(HttpMethod.PUT, RIGHTS, admin, Map.of("cashierIds", List.of(id), "rights", rights), null).getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  private List<String> mine() { return (List<String>) get(MINE, cashier).getBody().get("rights"); }

  private int status(HttpMethod m, String url, Object body) { return call(m, url, cashier, body, UUID.randomUUID().toString()).getStatusCode().value(); }

  @Test void aNewCashierHasTheUsualRightsAndTicksWorkAtOnceBothWays() {
    assertThat(mine()).containsExactlyInAnyOrderElementsOf(StaffRight.builtInRights().stream().map(Enum::name).toList()).contains("PAY_MONEY").doesNotContain("SALARY", "REPORTS");
    assertThat(status(HttpMethod.GET, A + "/coupons", null)).isEqualTo(403);
    assertThat(status(HttpMethod.GET, A + "/orders", null)).isEqualTo(200);
    List<String> next = new ArrayList<>(mine());
    next.add("COUPONS");
    next.add("REPORTS");
    next.remove("ORDERS");
    give(next);
    assertThat(status(HttpMethod.GET, A + "/coupons", null)).isEqualTo(200);
    assertThat(status(HttpMethod.GET, A + "/reports/financials", null)).isEqualTo(200);
    assertThat(status(HttpMethod.GET, A + "/reports/margin", null)).isEqualTo(200);
    assertThat(status(HttpMethod.GET, A + "/orders", null)).isEqualTo(403);
    give(List.of());
    assertThat(mine()).isEmpty();
    for (String url : List.of(A + "/coupons", A + "/orders", A + "/expenses", A + "/purchases", A + "/parties", "/api/v1/pos/products", "/api/v1/pos/sales")) {
      assertThat(status(HttpMethod.GET, url, null)).as(url).isEqualTo(403);
    }
    assertThat(status(HttpMethod.GET, "/api/v1/pos/shop", null)).as("shop card and shortcut keys").isEqualTo(200);
    assertThat(((Map) get(MINE, admin).getBody())).containsEntry("all", true);
  }

  @Test void payingOutFollowsItsTickOnVouchersPurchaseBillsAndPurchaseEntry() {
    Object party = post(A + "/parties/CUSTOMER", admin, Map.of("name", "Payee", "mobile", "9" + String.format("%09d", Math.abs(UUID.randomUUID().hashCode()) % 1_000_000_000L))).getBody().get("id");
    Map<String, Object> out = Map.of("partyType", "CUSTOMER", "partyId", party, "direction", "OUT", "amountPaise", 100, "mode", "CASH", "confirmExcess", true);
    assertThat(status(HttpMethod.POST, A + "/parties/vouchers", out)).isBetween(200, 201);
    assertThat(status(HttpMethod.POST, A + "/purchases/" + UUID.randomUUID() + "/payments", Map.of("amountPaise", 1, "mode", "CASH"))).isEqualTo(404);

    List<String> less = new ArrayList<>(mine());
    less.remove("PAY_MONEY");
    give(less);
    assertThat(status(HttpMethod.POST, A + "/parties/vouchers", out)).isEqualTo(403);
    assertThat(status(HttpMethod.POST, A + "/purchases/" + UUID.randomUUID() + "/payments", Map.of("amountPaise", 1, "mode", "CASH"))).isEqualTo(403);
    Map<String, Object> in = new java.util.HashMap<>(out);
    in.put("direction", "IN");
    assertThat(status(HttpMethod.POST, A + "/parties/vouchers", in)).as("receiving still works").isBetween(200, 201);
    Map<String, Object> bill = new java.util.HashMap<>(Map.of("supplierName", "S", "items", List.of(Map.of("productId", UUID.randomUUID(), "qty", 1, "unitCostPaise", 100))));
    for (var pay : List.of(Map.of("paymentStatus", "PAID"), Map.of("paymentStatus", " paid "), Map.of("paidPaise", 5))) {
      Map<String, Object> b = new java.util.HashMap<>(bill);
      b.putAll(pay);
      assertThat(status(HttpMethod.POST, A + "/purchases", b)).as(pay.toString()).isEqualTo(403);
    }
    assertThat(status(HttpMethod.POST, A + "/purchases", bill)).as("pay later is not refused").isNotEqualTo(403);
  }

  @Test void salaryIsSeenOnlyWithItsTickAndLoginsNever() {
    assertThat(status(HttpMethod.GET, A + "/payroll/staff", null)).isEqualTo(403);
    List<String> more = new ArrayList<>(mine());
    more.add("SALARY");
    give(more);
    assertThat(status(HttpMethod.GET, A + "/payroll/staff", null)).isEqualTo(200);
    assertThat((List<Map>) (List) getList(A + "/expense-heads", cashier)).anyMatch(h -> "Salary".equals(h.get("name")));
    assertThat(status(HttpMethod.GET, A + "/payroll/logins", null)).isEqualTo(403);
    assertThat(status(HttpMethod.PUT, A + "/payroll/staff/" + UUID.randomUUID() + "/login", Map.of())).isEqualTo(403);
  }

  @Test void aRightWithoutItsBaseRightIsDroppedAndBadRequestsChangeNothing() {
    give(List.of("PAY_MONEY", "SALARY", "ORDERS"));
    assertThat(mine()).containsExactly("ORDERS");
    assertThat(call(HttpMethod.PUT, RIGHTS, admin, Map.of("cashierIds", List.of(id), "rights", List.of("EVERYTHING")), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(call(HttpMethod.PUT, RIGHTS, admin, Map.of("cashierIds", List.of(id, UUID.randomUUID()), "rights", List.of("POS")), null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(mine()).containsExactly("ORDERS");
  }

  @Test void aCashierCannotChangeRightsAndEveryAddressNoRightListsIsForTheAdmin() {
    give(Arrays.stream(StaffRight.values()).map(Enum::name).toList());
    assertThat(mine()).hasSize(StaffRight.values().length);
    assertThat(status(HttpMethod.GET, RIGHTS, null)).isEqualTo(403);
    assertThat(status(HttpMethod.PUT, RIGHTS, Map.of("cashierIds", List.of(id), "rights", List.of()))).isEqualTo(403);
    assertThat(get(MINE, token(freshEmail())).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

    Set<String> closed = new TreeSet<>();
    for (var mapping : mappings) {
      mapping.getHandlerMethods().keySet().forEach(info -> {
        for (String p : info.getPatternValues()) {
          if (!p.startsWith(A + "/") && !p.startsWith("/api/v1/pos/")) continue;
          String url = p.replaceAll("\\{type[^}]*}", "CUSTOMER").replaceAll("\\{[^}]*}", "x");
          for (RequestMethod m : info.getMethodsCondition().getMethods()) {
            if (!StaffRight.allows(List.of(StaffRight.values()), m.name(), url)) closed.add(url.substring("/api/v1".length()).replaceAll("^(/admin/[^/]+(?:/shifts|/offline-exceptions)?).*", "$1") + " ");
          }
        }
      });
    }
    // a new endpoint shows up here until it is given to a right on purpose
    assertThat(closed.stream().map(String::strip)).containsExactlyInAnyOrder("/admin/audit-log", "/admin/cache", "/admin/config", "/admin/dashboard", "/admin/logs",
        "/admin/master", "/admin/me", "/admin/payment-methods", "/admin/payment-terminals", "/admin/payroll", "/admin/pos/offline-exceptions", "/admin/shop-profile",
        "/admin/shop-settings", "/admin/staff", "/admin/staff-rights", "/admin/updates");
  }
}
