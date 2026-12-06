package com.vijay.mall.payment.paytm.app;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.ratelimit.RateLimiter;
import com.vijay.mall.payment.infra.PaymentRepository;
import com.vijay.mall.payment.paytm.infra.PaytmChecksum;
import com.vijay.mall.payment.paytm.infra.PaytmNotificationEntity;
import com.vijay.mall.payment.paytm.infra.PaytmNotificationJpa;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Receives what Paytm pushes to us (payment status, refund, ARN, dispute...) and keeps our records consistent with it.
 *
 * <p>The rules, in order of importance:
 * <ol>
 *   <li><b>A notification is a hint, never the truth.</b> A payment status notification only makes us ask Paytm for the real status
 *       now ({@link TerminalPaymentService#recheck}); the existing state machine decides. A forged or wrong notification therefore
 *       cannot mark anything as paid. Polling stays the backup, so a notification that never comes costs nothing.</li>
 *   <li><b>Our refund queue stays the source of truth.</b> A refund notification only reconciles with a refund we already have
 *       ({@link PaymentRepository#applyRefundNotification}): it can confirm one as {@code ISSUED}, or note a failure, never create,
 *       change an issued one, or send money.</li>
 *   <li><b>Everything is kept as received</b> ({@code paytm_notification}), once: a repeated delivery has the same SHA-256 and is
 *       answered without being applied again. A notification whose checksum is wrong is kept too (for diagnosis, flagged, never applied)
 *       and answered 400.</li>
 * </ol>
 *
 * <p>UNVERIFIED against Paytm: which notifications Paytm sends for card machine and QR payments, their field names and how they are
 * signed are not confirmed (see {@code docs/frontend/73-paytm-terminal.md}). Both documented shapes are read: flat key/value pairs
 * (form or JSON) signed in {@code CHECKSUMHASH}, and {@code {head:{signature},body:{...}}} signed over the body text.
 */
@Service
public class PaytmNotificationService {
  private static final Logger log = LoggerFactory.getLogger(PaytmNotificationService.class);
  /** Longest body kept and read; anything longer is refused. */
  public static final int MAX_BODY = 16_000;
  private static final int PER_MINUTE = 120;

  /**
   * What one notification amounted to.
   * @param id the stored row
   * @param kind PAYMENT_STATUS, REFUND, REFUND_ARN, PAYMENT_ARN, DISPUTE or OTHER
   * @param duplicate true when this exact body was received before (nothing was applied again)
   * @param applied what was done, as stored
   */
  public record Result(UUID id, String kind, boolean duplicate, String applied) {}

  /** One stored notification as the admin sees it. */
  @io.swagger.v3.oas.annotations.media.Schema(name = "PaytmNotificationRow")
  public record Row(UUID id, String kind, String orderId, String txnId, String status, Long amountPaise, boolean verified, String applied,
                    String linkedType, UUID linkedId, String raw, Instant receivedAt) {}

  private record Parsed(Map<String, String> fields, String signature, String signedText) {}

  private final PaytmNotificationJpa store;
  private final PaytmSettings cfg;
  private final TerminalPaymentService terminal;
  private final PaymentRepository payments;
  private final AuditService audit;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final RateLimiter limiter;
  private final JsonMapper json;

  /** Creates the service. */
  public PaytmNotificationService(PaytmNotificationJpa store, PaytmSettings cfg, TerminalPaymentService terminal, PaymentRepository payments,
                                  AuditService audit, Clock clock, TransactionTemplate tx, RateLimiter limiter, JsonMapper json) {
    this.store = store;
    this.cfg = cfg;
    this.terminal = terminal;
    this.payments = payments;
    this.audit = audit;
    this.clock = clock;
    this.tx = tx;
    this.limiter = limiter;
    this.json = json;
  }

  /**
   * Takes one notification.
   *
   * @param body the raw request body, or null/blank when it came as a form (then {@code form} is used)
   * @param form the form fields, may be empty
   * @return what was done; a repeated delivery answers with the first outcome
   * @throws ApiException 400 {@code NOTIFICATION_INVALID} when it cannot be read or is too long, 400 {@code INVALID_SIGNATURE} when the
   *     checksum is wrong (the notification is still stored, flagged), 429 when more than 120 arrive a minute
   */
  public Result receive(String body, Map<String, String> form) {
    limiter.check("paytm-notify", PER_MINUTE, 60);
    String raw = body != null && !body.isBlank() ? body.strip() : formText(form);
    if (raw.isEmpty() || raw.length() > MAX_BODY) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "NOTIFICATION_INVALID", raw.isEmpty() ? "Empty notification" : "Notification too long", Map.of());
    }
    String key = sha256(raw);
    Optional<PaytmNotificationEntity> seen = store.findByEventKey(key);
    if (seen.isPresent()) return again(seen.get());
    Parsed parsed;
    try {
      parsed = parse(raw, form);
    } catch (RuntimeException e) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "NOTIFICATION_INVALID", "The notification could not be read", Map.of());
    }
    Map<String, String> n = normalised(parsed.fields());
    PaytmNotificationEntity row = PaytmNotificationEntity.create();
    row.eventKey = key;
    row.kind = kind(n);
    row.orderId = pick(n, "ORDERID", "MERCHANTTRANSACTIONID", "MERCHANTTXNID");
    row.txnId = pick(n, "TXNID", "TRANSACTIONID");
    row.status = pick(n, "STATUS", "RESULTSTATUS", "REFUNDSTATUS");
    row.amountPaise = rupeesToPaise(pick(n, "TXNAMOUNT", "REFUNDAMOUNT", "AMOUNT"));
    row.verified = verified(parsed);
    row.applied = "NONE";
    row.raw = raw;
    row.receivedAt = clock.instant();
    try {
      store.saveAndFlush(row);
    } catch (DataIntegrityViolationException raced) {
      return again(store.findByEventKey(key).orElseThrow());
    }
    if (!row.verified) {
      log.warn("Paytm notification {} kind={} refused: wrong checksum", row.id, row.kind);
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SIGNATURE", "Checksum does not match", Map.of());
    }
    apply(row, n);
    return new Result(row.id, row.kind, false, row.applied);
  }

  private static Result again(PaytmNotificationEntity e) { return new Result(e.id, e.kind, true, e.applied); }

  // ---------- applying ----------
  private void apply(PaytmNotificationEntity row, Map<String, String> n) {
    String applied = "NONE";
    String linkedType = null;
    UUID linkedId = null;
    try {
      switch (row.kind) {
        case "PAYMENT_STATUS" -> {
          Optional<UUID> id = row.orderId == null ? Optional.empty() : terminal.recheck(row.orderId);
          applied = id.isPresent() ? "RECHECKED" : "UNMATCHED";
          linkedType = id.isPresent() ? "TERMINAL_PAYMENT" : null;
          linkedId = id.orElse(null);
        }
        case "REFUND", "REFUND_ARN" -> {
          String text = row.status == null ? "" : row.status.toUpperCase(Locale.ROOT);
          boolean failed = text.contains("FAIL");
          boolean success = !failed && text.contains("SUCCESS");
          Optional<PaymentRepository.RefundUpdate> refund = payments.applyRefundNotification(pick(n, "REFID", "MERCHANTREFUNDID", "REFUNDREFID"),
              pick(n, "REFUNDID"), success, failed, pick(n, "RESPMSG", "RESULTMSG", "MESSAGE"), clock.instant());
          if (refund.isPresent()) {
            applied = refund.get().applied();
            linkedType = "REFUND";
            linkedId = refund.get().id();
          } else {
            Optional<UUID> id = row.orderId == null ? Optional.empty() : terminal.idOfTransaction(row.orderId);
            applied = id.isPresent() ? "RECORDED" : "UNMATCHED";
            linkedType = id.isPresent() ? "TERMINAL_PAYMENT" : null;
            linkedId = id.orElse(null);
          }
        }
        case "PAYMENT_ARN", "DISPUTE" -> {
          Optional<UUID> id = row.orderId == null ? Optional.empty() : terminal.idOfTransaction(row.orderId);
          applied = id.isPresent() ? "RECORDED" : "UNMATCHED";
          linkedType = id.isPresent() ? "TERMINAL_PAYMENT" : null;
          linkedId = id.orElse(null);
        }
        default -> applied = "IGNORED";
      }
    } catch (RuntimeException e) {
      // The notification is stored; polling and our own queue still settle the record. Paytm must not retry because of our trouble.
      log.warn("Applying Paytm notification {} failed: {}", row.id, e.getMessage());
      applied = "ERROR";
    }
    String finalApplied = applied;
    String finalType = linkedType;
    UUID finalId = linkedId;
    tx.executeWithoutResult(s -> store.findById(row.id).ifPresent(r -> {
      r.applied = finalApplied;
      r.linkedType = finalType;
      r.linkedId = finalId;
    }));
    row.applied = applied;
    audit.log(null, "PAYTM_NOTIFICATION", "paytm_notification", row.id, row.kind + " " + applied);
  }

  // ---------- reading ----------
  private Parsed parse(String raw, Map<String, String> form) {
    if (raw.startsWith("{")) {
      JsonNode root = json.readTree(raw);
      JsonNode head = root.path("head");
      if (root.path("body").isObject()) {
        int at = raw.indexOf("\"body\"");
        String after = raw.substring(raw.indexOf(':', at) + 1).strip();
        String signedText = after.substring(0, after.length() - 1).strip(); // the envelope's closing brace is not part of the body
        String sig = head.path("signature").asString(head.path("checksum").asString(""));
        return new Parsed(flatten(root.path("body")), sig, signedText);
      }
      Map<String, String> flat = flatten(root);
      return new Parsed(flat, null, null);
    }
    Map<String, String> fields = new LinkedHashMap<>();
    if (form != null && !form.isEmpty()) fields.putAll(form);
    else {
      for (String pair : raw.split("&")) {
        if (pair.isBlank()) continue;
        int eq = pair.indexOf('=');
        String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
        fields.put(k, eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
      }
    }
    return new Parsed(fields, null, null);
  }

  private static Map<String, String> flatten(JsonNode node) {
    Map<String, String> out = new LinkedHashMap<>();
    node.properties().forEach(e -> {
      JsonNode v = e.getValue();
      if (v.isObject()) flatten(v).forEach(out::putIfAbsent);
      else if (v.isValueNode() && !v.isNull()) out.putIfAbsent(e.getKey(), v.asString());
    });
    return out;
  }

  private boolean verified(Parsed p) {
    String key = cfg.merchantKey();
    if (key == null || key.isBlank()) return false;
    if (p.signedText() != null) return PaytmChecksum.verifySignature(p.signedText(), key, p.signature());
    String sig = null;
    Map<String, String> rest = new TreeMap<>();
    for (Map.Entry<String, String> e : p.fields().entrySet()) {
      if ("CHECKSUMHASH".equalsIgnoreCase(e.getKey())) sig = e.getValue();
      else rest.put(e.getKey(), e.getValue());
    }
    return sig != null && PaytmChecksum.verifyParams(rest, key, sig);
  }

  /** Upper-case keys without punctuation, so {@code orderId}, {@code ORDER_ID} and {@code ORDERID} read the same. */
  private static Map<String, String> normalised(Map<String, String> fields) {
    Map<String, String> n = new LinkedHashMap<>();
    fields.forEach((k, v) -> n.putIfAbsent(k.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", ""), v));
    return n;
  }

  private static String pick(Map<String, String> n, String... names) {
    for (String name : names) {
      String v = n.get(name);
      if (v != null && !v.isBlank()) return v.strip();
    }
    return null;
  }

  static String kind(Map<String, String> n) {
    boolean arn = n.containsKey("ARN");
    if (n.keySet().stream().anyMatch(k -> k.contains("DISPUTE") || k.contains("CHARGEBACK"))) return "DISPUTE";
    if (n.keySet().stream().anyMatch(k -> k.contains("REFUND") || k.equals("REFID"))) return arn ? "REFUND_ARN" : "REFUND";
    if (arn) return "PAYMENT_ARN";
    return pick(n, "ORDERID", "MERCHANTTRANSACTIONID", "MERCHANTTXNID") != null && pick(n, "STATUS", "RESULTSTATUS") != null ? "PAYMENT_STATUS" : "OTHER";
  }

  /** Rupees with two decimals ({@code 125.00}) in paise; null for anything else, so a paise-valued field is never misread. */
  static Long rupeesToPaise(String v) {
    if (v == null || !v.matches("\\d{1,12}\\.\\d{1,2}")) return null;
    return new BigDecimal(v).movePointRight(2).longValueExact();
  }

  private static String formText(Map<String, String> form) {
    if (form == null || form.isEmpty()) return "";
    StringBuilder sb = new StringBuilder();
    new TreeMap<>(form).forEach((k, v) -> sb.append(sb.length() == 0 ? "" : "&").append(k).append('=').append(v));
    return sb.toString();
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---------- admin ----------
  /** Newest first; a null or blank kind, or a null verified, means any. */
  public Page<Row> list(String kind, Boolean verified, int page, int size) {
    PageRequest req = PageRequest.of(Math.max(0, page), Page.clampSize(size));
    String k = kind == null || kind.isBlank() ? null : kind.strip().toUpperCase(Locale.ROOT);
    var r = k == null
        ? (verified == null ? store.findAllByOrderByReceivedAtDesc(req) : store.findByVerifiedOrderByReceivedAtDesc(verified, req))
        : (verified == null ? store.findByKindOrderByReceivedAtDesc(k, req) : store.findByKindAndVerifiedOrderByReceivedAtDesc(k, verified, req));
    return new Page<>(r.getContent().stream().map(e -> new Row(e.id, e.kind, e.orderId, e.txnId, e.status, e.amountPaise, e.verified, e.applied,
        e.linkedType, e.linkedId, e.raw.length() > 2000 ? e.raw.substring(0, 2000) : e.raw, e.receivedAt)).toList(), req.getPageNumber(), req.getPageSize(), r.getTotalElements());
  }
}
