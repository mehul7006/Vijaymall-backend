package com.vijay.mall.notification.app;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.outbox.OutboxMessage;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.notification.domain.OrderMessageKind;
import com.vijay.mall.notification.infra.OrderMessageRepository;
import com.vijay.mall.notification.infra.OrderMessageRepository.Message;
import com.vijay.mall.notification.infra.OrderMessageRepository.NewMessage;
import com.vijay.mall.notification.infra.OrderMessageRepository.Order;
import com.vijay.mall.pos.app.ShopService;
import com.vijay.mall.pos.app.WhatsAppSender;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tells customers on WhatsApp what happens to their online order. It listens to the same order events as the app notifications; a message is
 * queued only when the master switch and the switch of that {@link OrderMessageKind} are on and the customer has a mobile number, and is sent
 * within seconds. A failure is retried with growing waits and never touches the order.
 */
@Service
public class OrderWhatsAppService {
  private static final Logger log = LoggerFactory.getLogger(OrderWhatsAppService.class);
  static final int MAX_ATTEMPTS = 5;
  private static final List<Duration> WAITS = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1));
  private static final Duration LEASE = Duration.ofMinutes(10);
  /** A message still waiting after this long (WhatsApp down, or switched off meanwhile) is not worth sending any more. */
  static final Duration TOO_OLD = Duration.ofHours(12);
  private static final int MAX_REASON = 120;

  private final OrderMessageRepository repo;
  private final WhatsAppSender sender;
  private final RuntimeSettings settings;
  private final ShopService shop;
  private final AuditService audit;
  private final JsonMapper json;
  private final TransactionTemplate own;
  private final Clock clock;

  /** Creates the service. */
  public OrderWhatsAppService(OrderMessageRepository repo, WhatsAppSender sender, RuntimeSettings settings, ShopService shop, AuditService audit,
                              JsonMapper json, PlatformTransactionManager tm, Clock clock) {
    this.repo = repo;
    this.sender = sender;
    this.settings = settings;
    this.shop = shop;
    this.audit = audit;
    this.json = json;
    // The relay calls listeners inside its own transaction; a failed statement of ours must not spoil that one.
    this.own = new TransactionTemplate(tm);
    this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
  }

  private boolean on(OrderMessageKind k) { return settings.getBool(Settings.WHATSAPP_ENABLED) && settings.getBool(k.flag); }

  /** Queues the message of an order event; anything that goes wrong is logged and forgotten. */
  @EventListener
  public void on(OutboxMessage m) {
    try {
      switch (m.type()) {
        case "ORDER_PLACED" -> {
          // an order still waiting for its online payment is announced by the ORDER_STATUS event that follows the money
          if (on(OrderMessageKind.PLACED)) {
            queue(m, OrderMessageKind.PLACED, "", o -> !"PAYMENT_PENDING".equals(o.status()) && !"CANCELLED".equals(o.status()));
          }
        }
        case "ORDER_STATUS" -> {
          Optional<OrderMessageKind> k = OrderMessageKind.ofStatus(json.readTree(m.payload()).path("status").asString(""));
          if (k.isPresent() && on(k.get())) queue(m, k.get(), "", _ -> true);
        }
        case "ORDER_RETURN" -> {
          if (on(OrderMessageKind.RETURNED)) queue(m, OrderMessageKind.RETURNED, m.id().toString(), _ -> true);
        }
        default -> { }
      }
    } catch (RuntimeException e) {
      log.warn("Could not queue the WhatsApp message for {} {}: {}", m.type(), m.id(), e.getClass().getSimpleName());
    }
  }

  private void queue(OutboxMessage m, OrderMessageKind kind, String ref, Predicate<Order> wanted) {
    JsonNode p = json.readTree(m.payload());
    own.executeWithoutResult(_ -> {
      Order o = repo.order(UUID.fromString(p.path("orderId").asString(""))).filter(wanted).orElse(null);
      if (o == null) return;
      String mobile = mobile(o);
      if (mobile == null) {
        log.debug("Order {} has no mobile number: no WhatsApp message", o.orderNo());
        return;
      }
      repo.insertIfAbsent(new NewMessage(o.id(), kind.name(), ref, mobile, o.orderNo(), text(kind, o, p), o.totalPaise()), clock.instant());
    });
  }

  /** The contact number of the delivery, else the customer's own; null when neither is a usable Indian mobile number. */
  private String mobile(Order o) {
    String phone = null;
    if (o.address() != null) {
      try {
        phone = usable(json.readTree(o.address()).path("phone").asString(""));
      } catch (RuntimeException e) {
        log.debug("Order {} has an unreadable address", o.orderNo());
      }
    }
    return phone != null ? phone : usable(o.mobile());
  }

  private static String usable(String raw) {
    if (raw == null) return null;
    String m = raw.replaceAll("[\\s-]", "").replaceFirst("^\\+91", "");
    return m.matches("[6-9]\\d{9}") ? m : null;
  }

  private String text(OrderMessageKind kind, Order o, JsonNode p) {
    String language = settings.get(Settings.WHATSAPP_LANGUAGE);
    boolean gu = OrderMessageKind.isGujarati(language);
    String t = kind.text(language);
    if (kind == OrderMessageKind.PACKED && "PICKUP".equals(o.fulfilment())) return gu ? "પેક થઈ ગયો છે" : "is packed";
    if (kind == OrderMessageKind.CANCELLED) {
      String code = p.path("cancelCode").asString("");
      if ("PAYMENT_TIMEOUT".equals(code) || "PAYMENT_FAILED".equals(code)) return t + (gu ? " (ચુકવણી મળી નથી)" : " (the payment was not received)");
      String why = p.path("cancelReason").asString("").strip();
      if (!why.isEmpty()) t += " (" + (why.length() > MAX_REASON ? why.substring(0, MAX_REASON) + "..." : why) + ")";
    }
    long refund = p.path("refundPaise").asLong(0);
    if (kind == OrderMessageKind.RETURNED && refund > 0) t += (gu ? ", રિફંડ " : ", refund ") + rupees(refund);
    return t;
  }

  static String rupees(long paise) { return "Rs %d.%02d".formatted(paise / 100, paise % 100); }

  /** Every few seconds sends the messages that are due. */
  @Scheduled(fixedDelay = 5000, initialDelay = 20_000)
  public void deliverDue() {
    if (!settings.getBool(Settings.WHATSAPP_ENABLED)) return;
    try {
      Instant now = clock.instant();
      repo.expire(now.minus(TOO_OLD));
      repo.claimDue(now, now.plus(LEASE), 20).forEach(this::deliver);
    } catch (RuntimeException e) {
      log.warn("WhatsApp order message round failed: {}", e.getClass().getSimpleName());
    }
  }

  private void deliver(Message m) {
    try {
      String id = sender.sendTemplate(m.mobile(), settings.get(Settings.WHATSAPP_ORDER_TEMPLATE).trim(),
          List.of(shop.get().shopName(), m.orderNo(), m.statusText(), rupees(m.totalPaise())));
      repo.markSent(m.id(), id, clock.instant());
    } catch (WhatsAppSender.SendFailure f) {
      boolean more = f.retryable() && m.attempts() + 1 < MAX_ATTEMPTS;
      repo.markFailed(m.id(), f.getMessage(), more ? clock.instant().plus(WAITS.get(Math.min(m.attempts(), WAITS.size() - 1))) : null);
    } catch (RuntimeException e) {
      log.warn("WhatsApp order message {} could not be sent: {}", m.id(), e.getClass().getSimpleName());
      repo.markFailed(m.id(), "The message could not be prepared", null);
    }
  }

  /** The admin list, newest first; {@code status} PROBLEM (default), FAILED, PENDING, SENT or ALL. */
  public Page<Message> list(String status, int page, int size) {
    String s = status == null || status.isBlank() ? "PROBLEM" : status.strip().toUpperCase(Locale.ROOT);
    if (!List.of("PROBLEM", "FAILED", "PENDING", "SENT", "ALL").contains(s)) throw ApiException.validation("status", "PROBLEM, FAILED, PENDING, SENT or ALL");
    int n = Page.clampSize(size);
    int p = Math.max(0, page);
    List<Message> rows = repo.list(s, p, n);
    boolean more = rows.size() > n;
    List<Message> items = more ? rows.subList(0, n) : rows;
    return new Page<>(items, p, n, (long) p * n + items.size() + (more ? 1 : 0), !more, more);
  }

  /** Sends these messages again (already sent ones are skipped). 409 {@code WHATSAPP_OFF} while the master switch is off. */
  public int resend(UUID actor, List<UUID> ids) {
    if (!settings.getBool(Settings.WHATSAPP_ENABLED)) throw ApiException.conflict("WHATSAPP_OFF", "WhatsApp messages are switched off", Map.of());
    if (ids == null || ids.isEmpty() || ids.size() > 100 || ids.stream().anyMatch(i -> i == null)) throw ApiException.validation("ids", "give 1 to 100 messages");
    int n = repo.requeueUnsent(ids.stream().distinct().toList(), clock.instant());
    audit.log(actor, "ORDER_WHATSAPP_RESEND", "order_message", null, "queued=" + n);
    return n;
  }
}
