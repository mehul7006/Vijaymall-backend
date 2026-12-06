package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.payment.paytm.PaytmFakeServer;
import com.vijay.mall.payment.paytm.PaytmFakeServer.Script;
import com.vijay.mall.payment.paytm.infra.PaytmChecksum;
import com.vijay.mall.support.IntegrationTestBase;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/**
 * Paytm's notifications against the real endpoint, the real database and the in-JVM Paytm fake: a signed notification makes us ask Paytm
 * (and a lying one changes nothing), a repeated delivery is applied once, a wrong checksum is refused and kept, and the admin sees all of it.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaytmNotificationIT extends IntegrationTestBase {
  private static final PaytmFakeServer FAKE = new PaytmFakeServer();
  private static final String WEBHOOK = "/api/v1/payments/webhook/paytm";
  private static final String LIST = "/api/v1/admin/payments/paytm-notifications";
  private static final String PAYMENTS = "/api/v1/pos/terminal-payments";

  private static Map change(String key, String value) { return Map.of("key", key, "value", value); }

  @BeforeEach
  void setUp() {
    var res = call(HttpMethod.PUT, "/api/v1/admin/config", adminToken(), Map.of("changes", List.of(
        change("paytm.enabled", "true"), change("paytm.baseUrl", FAKE.baseUrl()), change("paytm.mid", "TESTMID123"),
        change("paytm.merchantKey", PaytmFakeServer.KEY), change("paytm.channelId", "EDC"), change("paytm.pollSeconds", "60"))), null);
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.OK);
    FAKE.fallback(Script.UPI_SUCCESS);
    FAKE.inactiveTerminals.clear();
  }

  @AfterAll
  void clean() {
    FAKE.close();
    call(HttpMethod.PUT, "/api/v1/admin/config", adminToken(), Map.of("changes", List.of(change("paytm.enabled", "false"), change("paytm.mid", ""),
        change("paytm.merchantKey", ""), change("paytm.channelId", ""), change("paytm.baseUrl", ""), change("paytm.pollSeconds", ""))), null);
    jdbc.update("update payment_terminal set active = false");
  }

  /** A pending card payment on a new machine: the sale reaches the fake, which will answer the next status call per its script. */
  private Map startPayment(Script script) {
    FAKE.next(script);
    String tid = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    var machine = post("/api/v1/admin/payment-terminals", adminToken(), Map.of("terminalId", tid, "name", "Notify " + tid));
    assertThat(machine.getStatusCode()).as(String.valueOf(machine.getBody())).isEqualTo(HttpStatus.CREATED);
    var res = call(HttpMethod.POST, PAYMENTS, adminToken(), Map.of("terminalId", machine.getBody().get("id"), "amountPaise", 12500, "reference", "INV/N"),
        UUID.randomUUID().toString());
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(res.getBody().get("status")).isEqualTo("PENDING");
    return res.getBody();
  }

  private static String orderId(Object paymentId) { return paymentId.toString().replace("-", ""); }

  private static Map<String, Object> signed(Map<String, String> fields) {
    Map<String, Object> body = new LinkedHashMap<>(fields);
    body.put("CHECKSUMHASH", PaytmChecksum.generateParamsSignature(fields, PaytmFakeServer.KEY));
    return body;
  }

  private Map payment(Object id) {
    var res = get(PAYMENTS + "/" + id, adminToken());
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
    return res.getBody();
  }

  private static Map<String, String> status(Object paymentId, String txn) {
    Map<String, String> f = new LinkedHashMap<>();
    f.put("ORDERID", orderId(paymentId));
    f.put("TXNID", txn);
    f.put("STATUS", "TXN_SUCCESS");
    return f;
  }

  @Test
  void aSignedNotificationMakesUsAskPaytmAndSettlesThePayment() {
    Map p = startPayment(Script.UPI_SUCCESS);
    long calls = FAKE.count("/ecr/V2/payment/status");
    var res = post(WEBHOOK, null, signed(status(p.get("id"), "TXN1")));
    assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(HttpStatus.OK);
    assertThat(res.getBody()).containsEntry("kind", "PAYMENT_STATUS").containsEntry("applied", "RECHECKED").containsEntry("duplicate", false);
    assertThat(FAKE.count("/ecr/V2/payment/status")).as("Paytm was asked").isEqualTo(calls + 1);
    Map paid = payment(p.get("id"));
    assertThat(paid.get("status")).isEqualTo("SUCCESS");
    assertThat(paid.get("rrn")).isEqualTo("998877665544");
  }

  @Test
  void aRepeatedDeliveryAndANotificationForAFinishedPaymentAskPaytmNothingMore() {
    Map p = startPayment(Script.UPI_SUCCESS);
    Map<String, Object> body = signed(status(p.get("id"), "TXN2"));
    assertThat(post(WEBHOOK, null, body).getBody()).containsEntry("applied", "RECHECKED");
    long calls = FAKE.count("/ecr/V2/payment/status");
    var again = post(WEBHOOK, null, body);
    assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(again.getBody()).containsEntry("duplicate", true);
    var later = post(WEBHOOK, null, signed(status(p.get("id"), "TXN2-later")));
    assertThat(later.getBody()).containsEntry("applied", "RECHECKED").containsEntry("duplicate", false);
    assertThat(FAKE.count("/ecr/V2/payment/status")).as("a finished payment is not checked again").isEqualTo(calls);
    assertThat(payment(p.get("id")).get("status")).isEqualTo("SUCCESS");
  }

  @Test
  void aCorrectlySignedButLyingNotificationCannotMarkAPaymentPaid() {
    Map p = startPayment(Script.PENDING_FOREVER);
    var res = post(WEBHOOK, null, signed(status(p.get("id"), "TXN3")));
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(res.getBody()).containsEntry("applied", "RECHECKED");
    assertThat(payment(p.get("id")).get("status")).as("Paytm said still pending, so it stays pending").isEqualTo("PENDING");
  }

  @Test
  void aWrongChecksumIsRefusedKeptAsUnverifiedAndChangesNothing() {
    Map p = startPayment(Script.UPI_SUCCESS);
    long calls = FAKE.count("/ecr/V2/payment/status");
    Map<String, Object> forged = signed(status(p.get("id"), "TXN4"));
    forged.put("CHECKSUMHASH", PaytmChecksum.generateParamsSignature(status(p.get("id"), "TXN4"), "fedcba9876543210"));
    var res = post(WEBHOOK, null, forged);
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(res.getBody()).containsEntry("code", "INVALID_SIGNATURE");
    assertThat(FAKE.count("/ecr/V2/payment/status")).isEqualTo(calls);
    assertThat(payment(p.get("id")).get("status")).isEqualTo("PENDING");
    var unverified = get(LIST + "?verified=false", adminToken()).getBody();
    assertThat((List<Map>) unverified.get("items")).anySatisfy(n -> {
      assertThat(n.get("orderId")).isEqualTo(orderId(p.get("id")));
      assertThat(n.get("verified")).isEqualTo(false);
      assertThat(n.get("applied")).isEqualTo("NONE");
    });
  }

  @Test
  void anOrderWeDoNotKnowIsKeptAsUnmatchedAndOnlyAdminsSeeTheList() {
    var res = post(WEBHOOK, null, signed(status("not-ours", "TXN5")));
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(res.getBody()).containsEntry("applied", "UNMATCHED");
    var list = get(LIST + "?kind=payment_status&size=50", adminToken());
    assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat((List<Map>) list.getBody().get("items")).anySatisfy(n -> {
      assertThat(n.get("kind")).isEqualTo("PAYMENT_STATUS");
      assertThat(n.get("applied")).isEqualTo("UNMATCHED");
      assertThat(n.get("verified")).isEqualTo(true);
    });
    assertThat(get(LIST, token("cashier@vijaysupermall.local")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(get(LIST, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }
}
