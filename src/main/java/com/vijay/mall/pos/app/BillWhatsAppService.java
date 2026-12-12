package com.vijay.mall.pos.app;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.pos.domain.PosRecords.SaleRecord;
import com.vijay.mall.pos.infra.BillMessageRepository;
import com.vijay.mall.pos.infra.BillMessageRepository.Message;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Sends the counter bill to the customer on WhatsApp. When the admin has switched the facility on ({@code whatsapp.billsEnabled}) and a bill has a
 * customer mobile number, a message is queued and sent within seconds; a failure is retried a few times with growing waits, and never
 * affects the bill itself. The cashier can send again (to the same or another number) from the receipt screen. The message carries a
 * private link to a text copy of the bill.
 */
@Service
public class BillWhatsAppService {
  private static final Logger log = LoggerFactory.getLogger(BillWhatsAppService.class);
  /** Tries before a message is given up. */
  static final int MAX_ATTEMPTS = 5;
  private static final List<Duration> WAITS = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1));
  /** Longer than 20 messages can take even when each one times out, so a message is not picked up twice while it is being sent. */
  private static final Duration LEASE = Duration.ofMinutes(10);
  private static final SecureRandom RANDOM = new SecureRandom();

  /** What the till shows about a bill's message. {@code status} is NONE (never queued), PENDING, SENT or FAILED. */
  public record Status(boolean enabled, String status, String mobile, int attempts, String error, Instant sentAt) {}

  private final BillMessageRepository repo;
  private final WhatsAppSender sender;
  private final RuntimeSettings settings;
  private final PosService pos;
  private final ShopService shop;
  private final AuditService audit;
  private final Clock clock;

  /** Creates the service. */
  public BillWhatsAppService(BillMessageRepository repo, WhatsAppSender sender, RuntimeSettings settings, PosService pos, ShopService shop,
                             AuditService audit, Clock clock) {
    this.repo = repo;
    this.sender = sender;
    this.settings = settings;
    this.pos = pos;
    this.shop = shop;
    this.audit = audit;
    this.clock = clock;
  }

  /** Whether the admin has switched bill messages on (their own switch and the one over all WhatsApp messages). */
  public boolean enabled() { return settings.getBool(Settings.WHATSAPP_ENABLED) && settings.getBool(Settings.WHATSAPP_BILLS_ENABLED); }

  /**
   * Called after a new counter bill was saved. Queues the message when the facility is on and the bill has a customer mobile number. Never throws:
   * the bill is already complete whatever happens here.
   */
  @EventListener
  void onSaleCompleted(PosService.SaleCompleted e) { onSale(e.sale()); }

  /**
   * Queues the message of a bill (see {@link #onSaleCompleted}).
   */
  public void onSale(SaleRecord sale) {
    try {
      if (!enabled() || sale.customerMobile() == null || sale.customerMobile().isBlank()) return;
      repo.insertIfAbsent(UUID.randomUUID(), sale.id(), token(), sale.customerMobile(), clock.instant());
    } catch (RuntimeException e) {
      log.warn("Could not queue the WhatsApp bill for sale {}: {}", sale.id(), e.getClass().getSimpleName());
    }
  }

  /** The message state of a bill, for the receipt screen. */
  public Status status(UUID saleId) {
    boolean on = enabled();
    return repo.findBySale(saleId).map(m -> new Status(on, m.status(), m.mobile(), m.attempts(), m.error(), m.sentAt()))
        .orElse(new Status(on, "NONE", null, 0, null, null));
  }

  /**
   * Sends the bill again, to {@code mobile} or, when that is blank, to the number on the bill. A bill already sent to the same number is not sent
   * twice unless {@code force} is true.
   * @throws ApiException 409 {@code WHATSAPP_OFF} when the admin has switched it off; 400 when there is no valid number
   */
  public Status send(UUID actor, UUID saleId, String mobile, boolean force) {
    if (!enabled()) throw ApiException.conflict("WHATSAPP_OFF", "Sending bills on WhatsApp is switched off in Configuration", Map.of());
    SaleRecord sale = pos.get(saleId);
    String number = mobile == null || mobile.isBlank() ? sale.customerMobile() : normalise(mobile);
    if (number == null || number.isBlank()) throw ApiException.validation("mobile", "enter the customer's 10 digit mobile number");
    Instant now = clock.instant();
    Optional<Message> old = repo.findBySale(saleId);
    if (old.isEmpty()) {
      repo.insertIfAbsent(UUID.randomUUID(), saleId, token(), number, now);
    } else if (force || !old.get().mobile().equals(number) || !"SENT".equals(old.get().status())) {
      repo.requeue(saleId, number, now);
    }
    audit.log(actor, "BILL_WHATSAPP", "pos_sale", saleId, "queued");
    deliverNow(saleId);
    return status(saleId);
  }

  /** The admin list of bill messages, newest first; {@code status} PROBLEM (default: failed or retrying), FAILED, PENDING, SENT or ALL. */
  public com.vijay.mall.common.Page<BillMessageRepository.Listed> list(String status, int page, int size) {
    String s = status == null || status.isBlank() ? "PROBLEM" : status.strip().toUpperCase(java.util.Locale.ROOT);
    if (!List.of("PROBLEM", "FAILED", "PENDING", "SENT", "ALL").contains(s)) throw ApiException.validation("status", "PROBLEM, FAILED, PENDING, SENT or ALL");
    int n = com.vijay.mall.common.Page.clampSize(size);
    int p = Math.max(0, page);
    List<BillMessageRepository.Listed> rows = repo.list(s, p, n);
    boolean more = rows.size() > n;
    List<BillMessageRepository.Listed> items = more ? rows.subList(0, n) : rows;
    return new com.vijay.mall.common.Page<>(items, p, n, (long) p * n + items.size() + (more ? 1 : 0), !more, more);
  }

  /**
   * Sends the bills of {@code saleIds} again to the number on each message (bills already sent are skipped); delivery follows within seconds.
   * @throws ApiException 409 {@code WHATSAPP_OFF} when switched off; 400 when the list is empty or longer than 100
   */
  public int resend(UUID actor, List<UUID> saleIds) {
    if (!enabled()) throw ApiException.conflict("WHATSAPP_OFF", "Sending bills on WhatsApp is switched off in Configuration", Map.of());
    if (saleIds == null || saleIds.isEmpty() || saleIds.size() > 100) throw ApiException.validation("saleIds", "give 1 to 100 bills");
    int n = repo.requeueUnsent(saleIds.stream().distinct().toList(), clock.instant());
    audit.log(actor, "BILL_WHATSAPP_RESEND", "bill_message", null, "queued=" + n);
    return n;
  }

  /** The plain-text bill behind a message's link, or empty for an unknown link. */
  public Optional<String> publicBill(String token) {
    if (token == null || token.length() < 20 || token.length() > 80) return Optional.empty();
    return repo.findByToken(token).map(m -> pos.receipt(m.saleId(), 48));
  }

  /** Every few seconds sends the messages that are due (new ones, and retries whose wait is over). */
  @Scheduled(fixedDelay = 5000, initialDelay = 15000)
  public void deliverDue() {
    if (!enabled()) return;
    try {
      claim(20, null).forEach(this::deliver);
    } catch (RuntimeException e) {
      log.warn("WhatsApp bill delivery round failed: {}", e.getClass().getSimpleName());
    }
  }

  private List<Message> claim(int limit, UUID saleId) {
    Instant now = clock.instant();
    return repo.claimDue(now, now.plus(LEASE), limit, saleId);
  }

  private void deliverNow(UUID saleId) {
    try {
      claim(1, saleId).forEach(this::deliver);
    } catch (RuntimeException e) {
      log.warn("WhatsApp bill delivery failed for sale {}: {}", saleId, e.getClass().getSimpleName());
    }
  }

  private void deliver(Message m) {
    Instant now = clock.instant();
    try {
      SaleRecord sale = pos.get(m.saleId());
      boolean withLink = settings.getBool(Settings.WHATSAPP_BILL_LINK);
      String link = withLink ? link(m.token()) : null;
      if (withLink && link == null) {
        repo.markFailed(m.id(), "Fill the public address of the shop server in Configuration > WhatsApp connection, or switch the bill link off", null);
        return;
      }
      String id = sender.sendBill(m.mobile(), shop.get().shopName(), sale.invoiceNo(), amount(sale.totalPaise()), link);
      repo.markSent(m.id(), id, now);
    } catch (WhatsAppSender.SendFailure f) {
      boolean more = f.retryable() && m.attempts() + 1 < MAX_ATTEMPTS;
      repo.markFailed(m.id(), f.getMessage(), more ? now.plus(WAITS.get(Math.min(m.attempts(), WAITS.size() - 1))) : null);
    } catch (RuntimeException e) {
      log.warn("WhatsApp bill {} could not be prepared: {}", m.id(), e.getClass().getSimpleName());
      repo.markFailed(m.id(), "The bill message could not be prepared", null);
    }
  }

  private String link(String token) {
    String base = settings.get(Settings.WHATSAPP_PUBLIC_BASE_URL).trim().replaceAll("/+$", "");
    return base.isEmpty() ? null : base + "/api/v1/public/bills/" + token;
  }

  /** {@code Rs 250.00} for 25000 paise. */
  static String amount(long paise) { return String.format("Rs %d.%02d", paise / 100, Math.abs(paise % 100)); }

  private static String normalise(String raw) {
    String m = raw.replaceAll("[\\s-]", "");
    if (m.startsWith("+91")) m = m.substring(3);
    if (!m.matches("[6-9]\\d{9}")) throw ApiException.validation("mobile", "enter a 10 digit mobile number");
    return m;
  }

  private static String token() {
    byte[] b = new byte[24];
    RANDOM.nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }
}
