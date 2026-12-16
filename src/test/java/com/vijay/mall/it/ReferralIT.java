package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** Refer and earn against real PostgreSQL: admin switch and coins, code, friend's code rules, reward on the first delivered order. */
class ReferralIT extends IntegrationTestBase {

  @BeforeEach
  void stock() { restock("Basmati Rice", 30); }

  @AfterEach
  void off() { jdbc.update("update referral_setting set enabled = false, referrer_coins = 50, referee_coins = 25, min_order_paise = 20000, max_per_month = 10, join_days = 7, welcome_coins = 0, require_first_order = true"); }

  private void settings(boolean on, int referrer, int referee, long minOrder, int maxPerMonth) {
    var r = call(HttpMethod.PUT, "/api/v1/admin/referral/settings", adminToken(),
        Map.of("enabled", on, "referrerCoins", referrer, "refereeCoins", referee, "minOrderPaise", minOrder, "maxPerMonth", maxPerMonth, "joinDays", 7, "welcomeCoins", 0), null);
    assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  private int coins(String token) { return ((Number) get("/api/v1/wallet", token).getBody().get("coins")).intValue(); }

  @SuppressWarnings("unchecked")
  private String deliveredOrder(String cust, int qty) {
    String admin = adminToken();
    var rice = ((List<Map<String, Object>>) get("/api/v1/products?size=50&includeOutOfStock=true", cust).getBody().get("items")).stream()
        .filter(p -> "Basmati Rice".equals(p.get("nameEn")) && "1 kg".equals(p.get("packSize"))).findFirst().orElseThrow();
    Map<String, Object> address = post("/api/v1/me/addresses", cust,
        Map.of("label", "Home", "line1", "12 Main Road", "area", "Station", "pincode", "390001", "isDefault", true)).getBody();
    var items = List.of(Map.of("productId", rice.get("id"), "qty", qty));
    long total = ((Number) post("/api/v1/cart/quote", cust, Map.of("items", items, "coinMode", "NONE", "fulfilment", "DELIVERY"))
        .getBody().get("totalPaise")).longValue();
    var order = call(HttpMethod.POST, "/api/v1/orders", cust, Map.of("items", items, "coinMode", "NONE", "fulfilment", "DELIVERY",
        "addressId", address.get("id"), "paymentMethod", "COD", "expectedTotalPaise", total), UUID.randomUUID().toString());
    assertThat(order.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String id = (String) order.getBody().get("id");
    for (String s : List.of("CONFIRMED", "PACKED", "OUT_FOR_DELIVERY", "DELIVERED")) {
      assertThat(post("/api/v1/admin/orders/" + id + "/status", admin, Map.of("status", s)).getStatusCode()).as(s).isEqualTo(HttpStatus.OK);
    }
    return id;
  }

  @Test
  void offMeansHiddenAndNoCodeCanBeUsed() {
    settings(false, 50, 25, 0, 10);
    String cust = token(freshEmail());
    Map<String, Object> mine = get("/api/v1/referral", cust).getBody();
    assertThat(mine).containsEntry("enabled", false).containsEntry("code", "");
    var r = post("/api/v1/referral/apply", cust, Map.of("code", "VSMAAAAAA"));
    assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(r.getBody().get("code")).isEqualTo("REFERRAL_OFF");
  }

  @Test
  void friendGetsCoinsWhenTheNewCustomersFirstOrderIsDelivered() {
    settings(true, 40, 15, 20000, 10);
    String friend = token(freshEmail());
    Map<String, Object> f = get("/api/v1/referral", friend).getBody();
    assertThat(f).containsEntry("enabled", true).containsEntry("referrerCoins", 40).containsEntry("refereeCoins", 15);
    String code = (String) f.get("code");
    assertThat(code).startsWith("VSM").hasSize(9);
    assertThat(get("/api/v1/referral", friend).getBody().get("code")).isEqualTo(code); // stays the same

    // own code and unknown codes are refused
    assertThat(post("/api/v1/referral/apply", friend, Map.of("code", code)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    String newbie = token(freshEmail());
    assertThat(post("/api/v1/referral/apply", newbie, Map.of("code", "VSM000000")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

    var applied = post("/api/v1/referral/apply", newbie, Map.of("code", " " + code.toLowerCase() + " "));
    assertThat(applied.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(applied.getBody()).containsEntry("appliedCode", code).containsEntry("appliedStatus", "PENDING").containsEntry("canApply", false);
    var twice = post("/api/v1/referral/apply", newbie, Map.of("code", code));
    assertThat(twice.getBody().get("code")).isEqualTo("REFERRAL_ALREADY_APPLIED");

    int friendBefore = coins(friend), newbieBefore = coins(newbie);
    deliveredOrder(newbie, 10); // Rs 1250
    assertThat(coins(friend) - friendBefore).isEqualTo(40);
    assertThat(coins(newbie) - newbieBefore).isEqualTo(15 + 12); // referral + the normal order coins
    Map<String, Object> after = get("/api/v1/referral", friend).getBody();
    assertThat(after).containsEntry("invited", 1).containsEntry("rewarded", 1).containsEntry("coinsEarned", 40);
    assertThat(get("/api/v1/referral", newbie).getBody()).containsEntry("appliedStatus", "REWARDED");

    // a second delivered order gives nothing more
    deliveredOrder(newbie, 10);
    assertThat(coins(friend) - friendBefore).isEqualTo(40);
    List<Map<String, Object>> list = getList("/api/v1/admin/referral/list", adminToken());
    assertThat(list).anyMatch(r -> code.equals(r.get("code")) && "REWARDED".equals(r.get("status")));
  }

  @Test
  void aSmallFirstOrderGivesNothingAndTheMonthlyLimitStopsTheFriendsCoins() {
    settings(true, 30, 10, 200000, 1); // first order must be Rs 2000 or more
    String friend = token(freshEmail());
    String code = (String) get("/api/v1/referral", friend).getBody().get("code");
    String small = token(freshEmail());
    post("/api/v1/referral/apply", small, Map.of("code", code));
    int before = coins(friend);
    deliveredOrder(small, 2); // Rs 250
    assertThat(coins(friend)).isEqualTo(before);
    assertThat(get("/api/v1/referral", small).getBody()).containsEntry("appliedStatus", "PENDING");

    settings(true, 30, 10, 0, 1);
    String a = token(freshEmail()), b = token(freshEmail());
    post("/api/v1/referral/apply", a, Map.of("code", code));
    post("/api/v1/referral/apply", b, Map.of("code", code));
    deliveredOrder(a, 2);
    deliveredOrder(b, 2);
    assertThat(coins(friend) - before).isEqualTo(30); // only one rewarded this month
    int bCoins = coins(b);
    assertThat(bCoins).isGreaterThanOrEqualTo(10); // the new customer still gets theirs
  }

  @Test
  void aCodeCannotBeUsedAfterTheFirstOrderOrLongAfterJoining() {
    settings(true, 30, 10, 0, 0);
    String friend = token(freshEmail());
    String code = (String) get("/api/v1/referral", friend).getBody().get("code");
    String ordered = token(freshEmail());
    deliveredOrder(ordered, 2);
    var r = post("/api/v1/referral/apply", ordered, Map.of("code", code));
    assertThat(r.getBody().get("code")).isEqualTo("REFERRAL_TOO_LATE");

    String oldEmail = freshEmail();
    String old = token(oldEmail);
    jdbc.update("update users set created_at = now() - interval '30 days' where email = ?", oldEmail);
    assertThat(get("/api/v1/referral", old).getBody()).containsEntry("canApply", false);
    assertThat(post("/api/v1/referral/apply", old, Map.of("code", code)).getBody().get("code")).isEqualTo("REFERRAL_TOO_LATE");
  }

  @Test
  void aWelcomeBonusComesAtOncePendingCoinsShowAndTheLinkIsRecorded() {
    var r = call(HttpMethod.PUT, "/api/v1/admin/referral/settings", adminToken(), Map.of("enabled", true, "referrerCoins", 60, "refereeCoins", 20,
        "minOrderPaise", 0, "maxPerMonth", 0, "joinDays", 7, "welcomeCoins", 5), null);
    assertThat(r.getBody()).containsEntry("welcomeCoins", 5);
    String friend = token(freshEmail());
    String code = (String) get("/api/v1/referral", friend).getBody().get("code");
    String viaLink = token(freshEmail());
    int before = coins(viaLink);
    var applied = post("/api/v1/referral/apply", viaLink, Map.of("code", code, "source", "LINK"));
    assertThat(applied.getBody()).containsEntry("welcomeCoins", 5).containsEntry("myPendingCoins", 20);
    assertThat(coins(viaLink) - before).isEqualTo(5); // the welcome bonus, straight away
    String typed = token(freshEmail());
    post("/api/v1/referral/apply", typed, Map.of("code", code));
    assertThat(get("/api/v1/referral", friend).getBody()).containsEntry("invited", 2).containsEntry("pendingCoins", 120);
    List<Map<String, Object>> list = getList("/api/v1/admin/referral/list", adminToken());
    assertThat(list.stream().filter(x -> code.equals(x.get("code"))).map(x -> x.get("source"))).containsExactlyInAnyOrder("LINK", "CODE");
    deliveredOrder(viaLink, 2);
    assertThat(get("/api/v1/referral", friend).getBody()).containsEntry("pendingCoins", 60).containsEntry("coinsEarned", 60);
    assertThat(get("/api/v1/referral", viaLink).getBody()).containsEntry("myPendingCoins", 0);
  }

  @Test
  void withTheFirstOrderRuleOffBothGetTheirCoinsAtSignUp() {
    var r = call(HttpMethod.PUT, "/api/v1/admin/referral/settings", adminToken(), Map.of("enabled", true, "referrerCoins", 40, "refereeCoins", 15,
        "minOrderPaise", 0, "maxPerMonth", 0, "joinDays", 7, "welcomeCoins", 5, "requireFirstOrder", false), null);
    assertThat(r.getBody()).containsEntry("requireFirstOrder", false);
    String friend = token(freshEmail());
    String code = (String) get("/api/v1/referral", friend).getBody().get("code");
    String newbie = token(freshEmail());
    int f0 = coins(friend), n0 = coins(newbie);
    var applied = post("/api/v1/referral/apply", newbie, Map.of("code", code));
    assertThat(applied.getBody()).containsEntry("appliedStatus", "REWARDED").containsEntry("myPendingCoins", 0).containsEntry("requireFirstOrder", false);
    assertThat(coins(friend) - f0).isEqualTo(40);
    assertThat(coins(newbie) - n0).isEqualTo(5 + 15); // welcome + the friend's coins, no order needed
    deliveredOrder(newbie, 2); // a later order gives nothing more
    assertThat(coins(friend) - f0).isEqualTo(40);
    // switched back on: the next friend waits for the first order again
    call(HttpMethod.PUT, "/api/v1/admin/referral/settings", adminToken(), Map.of("enabled", true, "referrerCoins", 40, "refereeCoins", 15,
        "minOrderPaise", 0, "maxPerMonth", 0, "joinDays", 7, "welcomeCoins", 0, "requireFirstOrder", true), null);
    String second = token(freshEmail());
    post("/api/v1/referral/apply", second, Map.of("code", code));
    assertThat(coins(friend) - f0).isEqualTo(40);
    assertThat(get("/api/v1/referral", second).getBody()).containsEntry("appliedStatus", "PENDING");
  }

  @Test
  void onlyTheAdminChangesTheSettingsAndBadNumbersAreRefused() {
    var cashierTry = call(HttpMethod.PUT, "/api/v1/admin/referral/settings", token(freshEmail()),
        Map.of("enabled", true, "referrerCoins", 1, "refereeCoins", 1, "minOrderPaise", 0, "maxPerMonth", 0, "joinDays", 7, "welcomeCoins", 0), null);
    assertThat(cashierTry.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    var bad = call(HttpMethod.PUT, "/api/v1/admin/referral/settings", adminToken(),
        Map.of("enabled", true, "referrerCoins", -5, "refereeCoins", 1, "minOrderPaise", 0, "maxPerMonth", 0, "joinDays", 7, "welcomeCoins", 0), null);
    assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    settings(true, 70, 35, 50000, 5);
    assertThat(get("/api/v1/admin/referral/settings", adminToken()).getBody())
        .containsEntry("enabled", true).containsEntry("referrerCoins", 70).containsEntry("refereeCoins", 35);
  }
}
