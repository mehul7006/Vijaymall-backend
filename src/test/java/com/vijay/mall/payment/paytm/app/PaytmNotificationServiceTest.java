package com.vijay.mall.payment.paytm.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.ratelimit.RateLimiter;
import com.vijay.mall.payment.infra.PaymentRepository;
import com.vijay.mall.payment.infra.PaymentRepository.RefundUpdate;
import com.vijay.mall.payment.paytm.PaytmFakeServer;
import com.vijay.mall.payment.paytm.PaytmTestSettings;
import com.vijay.mall.payment.paytm.infra.PaytmChecksum;
import com.vijay.mall.payment.paytm.infra.PaytmNotificationEntity;
import com.vijay.mall.payment.paytm.infra.PaytmNotificationJpa;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the Paytm notification receiver does with each kind of notification. The checksums are made with our own signing code, so these tests
 * prove the receiver's rules (hint not truth, our refund queue stays the source of truth, kept once, bad checksum never applied), not
 * that Paytm signs the same way: that is on the go-live list.
 */
class PaytmNotificationServiceTest {
  private static final String KEY = PaytmFakeServer.KEY;
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-13T10:00:00Z"), ZoneOffset.UTC);

  private final Map<String, PaytmNotificationEntity> byKey = new HashMap<>();
  private final Map<UUID, PaytmNotificationEntity> byId = new HashMap<>();
  private PaytmNotificationJpa store;
  private TerminalPaymentService terminal;
  private PaymentRepository payments;
  private AuditService audit;
  private Map<String, String> cfg;
  private PaytmNotificationService service;

  @BeforeEach
  void setUp() {
    store = mock(PaytmNotificationJpa.class);
    terminal = mock(TerminalPaymentService.class);
    payments = mock(PaymentRepository.class);
    audit = mock(AuditService.class);
    when(store.findByEventKey(anyString())).thenAnswer(i -> Optional.ofNullable(byKey.get(i.<String>getArgument(0))));
    when(store.saveAndFlush(any())).thenAnswer(i -> {
      PaytmNotificationEntity e = i.getArgument(0);
      byKey.put(e.eventKey, e);
      byId.put(e.id, e);
      return e;
    });
    when(store.findById(any())).thenAnswer(i -> Optional.ofNullable(byId.get(i.<UUID>getArgument(0))));
    cfg = PaytmTestSettings.values("http://unused");
    service = build();
  }

  private PaytmNotificationService build() {
    return new PaytmNotificationService(store, PaytmTestSettings.of(cfg), terminal, payments, audit, CLOCK, mockTx(), new RateLimiter(CLOCK), JSON);
  }

  @SuppressWarnings("unchecked")
  private TransactionTemplate mockTx() {
    TransactionTemplate tx = mock(TransactionTemplate.class);
    doAnswer(i -> {
      ((Consumer<Object>) i.getArgument(0)).accept(null);
      return null;
    }).when(tx).executeWithoutResult(any());
    return tx;
  }

  private static Map<String, String> fields(String... kv) {
    Map<String, String> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
    return m;
  }

  /** The fields plus a checksum made the way {@link PaytmChecksum#verifyParams} reads it, as a flat JSON body. */
  private static String flatJson(Map<String, String> f, String key) {
    Map<String, String> all = new LinkedHashMap<>(f);
    all.put("CHECKSUMHASH", PaytmChecksum.generateParamsSignature(f, key));
    return JSON.writeValueAsString(all);
  }

  private PaytmNotificationEntity only() {
    assertThat(byKey).hasSize(1);
    return byKey.values().iterator().next();
  }

  private static void assertRefused(Runnable r, String code) {
    assertThatThrownBy(r::run).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
  }

  // ---------- payment status: a hint that makes us ask Paytm ----------
  @Test
  void aPaymentStatusNotificationMakesUsAskPaytmAboutThatOrderAndKeepsEverything() {
    UUID pid = UUID.randomUUID();
    when(terminal.recheck("o1")).thenReturn(Optional.of(pid));
    var f = fields("ORDERID", "o1", "TXNID", "t1", "STATUS", "TXN_SUCCESS", "TXNAMOUNT", "125.00", "PAYMENTMODE", "UPI");
    var r = service.receive(flatJson(f, KEY), Map.of());
    assertThat(r.kind()).isEqualTo("PAYMENT_STATUS");
    assertThat(r.duplicate()).isFalse();
    assertThat(r.applied()).isEqualTo("RECHECKED");
    PaytmNotificationEntity e = only();
    assertThat(e.verified).isTrue();
    assertThat(e.orderId).isEqualTo("o1");
    assertThat(e.txnId).isEqualTo("t1");
    assertThat(e.status).isEqualTo("TXN_SUCCESS");
    assertThat(e.amountPaise).isEqualTo(12500L);
    assertThat(e.linkedType).isEqualTo("TERMINAL_PAYMENT");
    assertThat(e.linkedId).isEqualTo(pid);
    assertThat(e.applied).isEqualTo("RECHECKED");
    assertThat(e.receivedAt).isEqualTo(CLOCK.instant());
    assertThat(e.raw).contains("\"ORDERID\":\"o1\"");
    verify(terminal).recheck("o1");
    verify(audit).log(null, "PAYTM_NOTIFICATION", "paytm_notification", e.id, "PAYMENT_STATUS RECHECKED");
  }

  @Test
  void anOrderWeDoNotKnowIsKeptAsUnmatchedAndChangesNothing() {
    var r = service.receive(flatJson(fields("ORDERID", "unknown", "STATUS", "TXN_SUCCESS"), KEY), Map.of());
    assertThat(r.applied()).isEqualTo("UNMATCHED");
    assertThat(only().linkedId).isNull();
    assertThat(only().linkedType).isNull();
  }

  @Test
  void aRepeatedDeliveryIsAnsweredWithTheFirstOutcomeAndNotAppliedAgain() {
    when(terminal.recheck("o1")).thenReturn(Optional.of(UUID.randomUUID()));
    String body = flatJson(fields("ORDERID", "o1", "STATUS", "TXN_SUCCESS"), KEY);
    var first = service.receive(body, Map.of());
    var second = service.receive(body, Map.of());
    assertThat(second.duplicate()).isTrue();
    assertThat(second.id()).isEqualTo(first.id());
    assertThat(second.applied()).isEqualTo("RECHECKED");
    verify(terminal, times(1)).recheck("o1");
    assertThat(byKey).hasSize(1);
  }

  @Test
  void aDeliveryThatRacesAnotherIsRecognisedByTheDatabase() {
    PaytmNotificationEntity first = PaytmNotificationEntity.create();
    first.kind = "PAYMENT_STATUS";
    first.applied = "RECHECKED";
    PaytmNotificationJpa racing = mock(PaytmNotificationJpa.class);
    when(racing.findByEventKey(anyString())).thenReturn(Optional.empty(), Optional.of(first));
    when(racing.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("event_key"));
    var s = new PaytmNotificationService(racing, PaytmTestSettings.of(cfg), terminal, payments, audit, CLOCK, mockTx(), new RateLimiter(CLOCK), JSON);
    var r = s.receive(flatJson(fields("ORDERID", "o1", "STATUS", "X"), KEY), Map.of());
    assertThat(r.duplicate()).isTrue();
    assertThat(r.id()).isEqualTo(first.id);
    verify(terminal, never()).recheck(anyString());
  }

  // ---------- the checksum ----------
  @Test
  void aWrongChecksumIsKeptFlaggedAndNeverApplied() {
    String body = flatJson(fields("ORDERID", "o1", "STATUS", "TXN_SUCCESS"), "fedcba9876543210");
    assertRefused(() -> service.receive(body, Map.of()), "INVALID_SIGNATURE");
    PaytmNotificationEntity e = only();
    assertThat(e.verified).isFalse();
    assertThat(e.applied).isEqualTo("NONE");
    verify(terminal, never()).recheck(anyString());
    verify(audit, never()).log(any(), anyString(), anyString(), any(), anyString());
  }

  @Test
  void aNotificationWithNoChecksumOrNoMerchantKeyCannotBeVerified() {
    assertRefused(() -> service.receive("{\"ORDERID\":\"o1\",\"STATUS\":\"X\"}", Map.of()), "INVALID_SIGNATURE");
    cfg.put("paytm.merchantKey", "");
    assertRefused(() -> service.receive(flatJson(fields("ORDERID", "o2", "STATUS", "X"), KEY), Map.of()), "INVALID_SIGNATURE");
    assertThat(byKey.values()).allMatch(e -> !e.verified);
  }

  @Test
  void theHeadAndBodyShapeIsSignedOverTheBodyText() {
    when(terminal.recheck("o9")).thenReturn(Optional.of(UUID.randomUUID()));
    String bodyText = "{\"ORDERID\":\"o9\",\"STATUS\":\"TXN_SUCCESS\",\"resultInfo\":{\"resultMsg\":\"ok\"},\"list\":[1],\"none\":null}";
    String sig = PaytmChecksum.generateSignature(bodyText, KEY);
    var r = service.receive("{\"head\":{\"signature\":\"" + sig + "\"},\"body\":" + bodyText + "}", Map.of());
    assertThat(r.applied()).isEqualTo("RECHECKED");
    assertThat(only().status).isEqualTo("TXN_SUCCESS");
    // the same with the signature named checksum, and a tampered body
    byKey.clear();
    var r2 = service.receive("{\"head\":{\"checksum\":\"" + sig + "\"},\"body\":" + bodyText + "}", Map.of());
    assertThat(r2.applied()).isEqualTo("RECHECKED");
    assertRefused(() -> service.receive("{\"head\":{\"signature\":\"" + sig + "\"},\"body\":" + bodyText.replace("o9", "o8") + "}", Map.of()), "INVALID_SIGNATURE");
  }

  @Test
  void formFieldsAndUrlEncodedBodiesAreBothRead() {
    when(terminal.recheck(anyString())).thenReturn(Optional.of(UUID.randomUUID()));
    var f = fields("ORDERID", "o3", "STATUS", "TXN_SUCCESS");
    Map<String, String> form = new LinkedHashMap<>(f);
    form.put("CHECKSUMHASH", PaytmChecksum.generateParamsSignature(f, KEY));
    assertThat(service.receive(null, form).applied()).isEqualTo("RECHECKED");
    assertThat(service.receive("  ", form).duplicate()).isTrue();
    // a raw url-encoded body, with an empty pair and a field without a value
    var g = fields("ORDERID", "o4", "STATUS", "S", "FLAG", "");
    String sig = URLEncoder.encode(PaytmChecksum.generateParamsSignature(g, KEY), StandardCharsets.UTF_8);
    var r = service.receive("ORDERID=o4&&FLAG&STATUS=S&CHECKSUMHASH=" + sig, Map.of());
    assertThat(r.applied()).isEqualTo("RECHECKED");
    verify(terminal).recheck("o4");
  }

  // ---------- refunds: our queue stays the source of truth ----------
  @Test
  void aRefundNotificationConfirmsOurQueuedRefund() {
    UUID refund = UUID.randomUUID();
    when(payments.applyRefundNotification(eq(refund.toString()), eq("PRF1"), eq(true), eq(false), any(), any()))
        .thenReturn(Optional.of(new RefundUpdate(refund, "REFUND_ISSUED")));
    var f = fields("ORDERID", "o5", "REFUNDID", "PRF1", "REFID", refund.toString(), "STATUS", "TXN_SUCCESS", "RESPMSG", "done", "REFUNDAMOUNT", "10.50");
    var r = service.receive(flatJson(f, KEY), Map.of());
    assertThat(r.kind()).isEqualTo("REFUND");
    assertThat(r.applied()).isEqualTo("REFUND_ISSUED");
    assertThat(only().linkedType).isEqualTo("REFUND");
    assertThat(only().linkedId).isEqualTo(refund);
    assertThat(only().amountPaise).isEqualTo(1050L);
    verify(terminal, never()).idOfTransaction(anyString());
  }

  @Test
  void aFailedOrPendingRefundIsPassedOnAsSuchAndTheRefundQueueDecides() {
    UUID refund = UUID.randomUUID();
    when(payments.applyRefundNotification(any(), any(), eq(false), eq(true), any(), any())).thenReturn(Optional.of(new RefundUpdate(refund, "REFUND_FAILED_NOTED")));
    when(payments.applyRefundNotification(any(), any(), eq(false), eq(false), any(), any())).thenReturn(Optional.of(new RefundUpdate(refund, "RECORDED")));
    assertThat(service.receive(flatJson(fields("ORDERID", "o6", "MERCHANTREFUNDID", "x", "STATUS", "TXN_FAILURE"), KEY), Map.of()).applied()).isEqualTo("REFUND_FAILED_NOTED");
    assertThat(service.receive(flatJson(fields("ORDERID", "o6", "REFUNDREFID", "x", "REFUNDSTATUS", "PENDING"), KEY), Map.of()).applied()).isEqualTo("RECORDED");
    assertThat(service.receive(flatJson(fields("ORDERID", "o6", "REFUNDID", "x"), KEY), Map.of()).applied()).isEqualTo("RECORDED");
  }

  @Test
  void aRefundWeDoNotHaveIsLinkedToTheMachinePaymentWhenThatIsOursElseUnmatched() {
    UUID pid = UUID.randomUUID();
    when(terminal.idOfTransaction("mine")).thenReturn(Optional.of(pid));
    var known = service.receive(flatJson(fields("ORDERID", "mine", "REFUNDID", "R1", "ARN", "A1", "STATUS", "TXN_SUCCESS"), KEY), Map.of());
    assertThat(known.kind()).isEqualTo("REFUND_ARN");
    assertThat(known.applied()).isEqualTo("RECORDED");
    assertThat(byId.get(known.id()).linkedType).isEqualTo("TERMINAL_PAYMENT");
    assertThat(byId.get(known.id()).linkedId).isEqualTo(pid);
    assertThat(service.receive(flatJson(fields("ORDERID", "theirs", "REFUNDID", "R2", "STATUS", "TXN_SUCCESS"), KEY), Map.of()).applied()).isEqualTo("UNMATCHED");
    assertThat(service.receive(flatJson(fields("REFUNDID", "R3", "STATUS", "TXN_SUCCESS"), KEY), Map.of()).applied()).isEqualTo("UNMATCHED");
    verify(terminal, never()).idOfTransaction(eq("R3"));
  }

  // ---------- other kinds ----------
  @Test
  void arnAndDisputeNotificationsAreRecordedAgainstTheMachinePaymentOnly() {
    UUID pid = UUID.randomUUID();
    when(terminal.idOfTransaction("mine")).thenReturn(Optional.of(pid));
    assertThat(service.receive(flatJson(fields("ORDERID", "mine", "ARN", "A1", "TXNID", "t"), KEY), Map.of()).kind()).isEqualTo("PAYMENT_ARN");
    var dispute = service.receive(flatJson(fields("ORDERID", "mine", "DISPUTE_STATUS", "OPEN"), KEY), Map.of());
    assertThat(dispute.kind()).isEqualTo("DISPUTE");
    assertThat(dispute.applied()).isEqualTo("RECORDED");
    assertThat(service.receive(flatJson(fields("ORDERID", "other", "CHARGEBACK_ID", "c1"), KEY), Map.of()).applied()).isEqualTo("UNMATCHED");
    assertThat(service.receive(flatJson(fields("ARN", "A2", "BANKTXNID", "b"), KEY), Map.of()).applied()).isEqualTo("UNMATCHED");
  }

  @Test
  void aNotificationOfAKindWeDoNotKnowIsKeptAndIgnored() {
    var r = service.receive(flatJson(fields("FOO", "bar"), KEY), Map.of());
    assertThat(r.kind()).isEqualTo("OTHER");
    assertThat(r.applied()).isEqualTo("IGNORED");
  }

  @Test
  void troubleWhileApplyingNeverFailsTheDeliveryAndPollingStillCoversIt() {
    when(terminal.recheck("o1")).thenThrow(new IllegalStateException("db down"));
    var r = service.receive(flatJson(fields("ORDERID", "o1", "STATUS", "X"), KEY), Map.of());
    assertThat(r.applied()).isEqualTo("ERROR");
    assertThat(only().applied).isEqualTo("ERROR");
  }

  // ---------- bad input ----------
  @Test
  void emptyUnreadableAndHugeBodiesAreRefused() {
    assertRefused(() -> service.receive(null, null), "NOTIFICATION_INVALID");
    assertRefused(() -> service.receive("  ", Map.of()), "NOTIFICATION_INVALID");
    assertRefused(() -> service.receive("{not json", Map.of()), "NOTIFICATION_INVALID");
    assertRefused(() -> service.receive("x".repeat(PaytmNotificationService.MAX_BODY + 1), Map.of()), "NOTIFICATION_INVALID");
    assertThat(byKey).isEmpty();
  }

  @Test
  void moreThanOneHundredTwentyAMinuteAreRefused() {
    for (int i = 0; i < 120; i++) {
      String body = "{\"N\":\"" + i + "\"}";
      assertRefused(() -> service.receive(body, Map.of()), "INVALID_SIGNATURE");
    }
    assertRefused(() -> service.receive("{\"N\":\"last\"}", Map.of()), "RATE_LIMITED");
  }

  // ---------- helpers and the admin list ----------
  @Test
  void kindAndAmountReading() {
    assertThat(PaytmNotificationService.kind(Map.of("ORDERID", "a", "STATUS", "x"))).isEqualTo("PAYMENT_STATUS");
    assertThat(PaytmNotificationService.kind(Map.of("MERCHANTTRANSACTIONID", "a", "RESULTSTATUS", "S"))).isEqualTo("PAYMENT_STATUS");
    assertThat(PaytmNotificationService.kind(Map.of("ORDERID", "a"))).isEqualTo("OTHER");
    assertThat(PaytmNotificationService.kind(Map.of("ARN", "1"))).isEqualTo("PAYMENT_ARN");
    assertThat(PaytmNotificationService.kind(Map.of("REFID", "1"))).isEqualTo("REFUND");
    assertThat(PaytmNotificationService.kind(Map.of("CHARGEBACKID", "1", "REFUNDID", "2"))).isEqualTo("DISPUTE");
    assertThat(PaytmNotificationService.rupeesToPaise("125.00")).isEqualTo(12500L);
    assertThat(PaytmNotificationService.rupeesToPaise("1.5")).isEqualTo(150L);
    assertThat(PaytmNotificationService.rupeesToPaise("12500")).isNull();
    assertThat(PaytmNotificationService.rupeesToPaise("1.234")).isNull();
    assertThat(PaytmNotificationService.rupeesToPaise(null)).isNull();
  }

  @Test
  void theAdminListFiltersByKindAndVerifiedAndCutsLongBodies() {
    PaytmNotificationEntity e = PaytmNotificationEntity.create();
    e.kind = "REFUND";
    e.raw = "r".repeat(3000);
    e.verified = true;
    e.applied = "RECORDED";
    PageRequest req = PageRequest.of(0, 20);
    var page = new PageImpl<>(List.of(e), req, 1);
    when(store.findAllByOrderByReceivedAtDesc(req)).thenReturn(page);
    when(store.findByVerifiedOrderByReceivedAtDesc(false, req)).thenReturn(page);
    when(store.findByKindOrderByReceivedAtDesc("REFUND", req)).thenReturn(page);
    when(store.findByKindAndVerifiedOrderByReceivedAtDesc("REFUND", true, req)).thenReturn(page);
    var all = service.list(null, null, 0, 20);
    assertThat(all.items()).hasSize(1);
    assertThat(all.items().get(0).raw()).hasSize(2000);
    assertThat(all.total()).isEqualTo(1);
    assertThat(service.list(" ", null, -3, 20).items()).hasSize(1);
    assertThat(service.list(null, false, 0, 20).items()).hasSize(1);
    assertThat(service.list("refund", null, 0, 20).items()).hasSize(1);
    assertThat(service.list("Refund", true, 0, 20).items()).hasSize(1);
    e.raw = "short";
    assertThat(service.list(null, null, 0, 20).items().get(0).raw()).isEqualTo("short");
  }
}
