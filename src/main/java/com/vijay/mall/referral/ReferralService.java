package com.vijay.mall.referral;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.order.domain.OrderChanged;
import com.vijay.mall.order.domain.OrderStatus;
import com.vijay.mall.wallet.app.WalletService;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Refer and earn (shown in the mobile app only). Every customer has a code to share. A new customer may enter a friend's code once,
 * within {@code joinDays} of joining and before their first order. When that customer's first online order is delivered or picked up
 * and is worth at least {@code minOrderPaise}, the friend gets {@code referrerCoins} and the new customer {@code refereeCoins}, as
 * normal coins with the normal expiry. The friend is rewarded for at most {@code maxPerMonth} referrals a month (0 = no limit); past
 * that the new customer still gets theirs. The admin changes the numbers at any time; a reward uses the numbers in force when it is
 * given. With the program off the app hides it, no code can be entered and no reward is given.
 */
@Service
public class ReferralService {
  private static final Logger log = LoggerFactory.getLogger(ReferralService.class);
  private static final ZoneId SHOP = ZoneId.of("Asia/Kolkata");
  private static final String ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"; // no 0/O, 1/I
  private static final SecureRandom RANDOM = new SecureRandom();

  /** What the admin sets. */
  public record ReferralSettings(boolean enabled, int referrerCoins, int refereeCoins, long minOrderPaise, int maxPerMonth, int joinDays,
                                 int welcomeCoins, Boolean requireFirstOrder) {
    /** True unless the admin switched the first-order rule off (an older client that does not send it keeps it on). */
    public boolean firstOrderNeeded() { return requireFirstOrder == null || requireFirstOrder; }
  }

  /** A customer's own view. {@code appliedCode} is the friend's code they entered, if any. */
  public record MyReferral(boolean enabled, String code, int referrerCoins, int refereeCoins, long minOrderPaise, int joinDays,
                           int invited, int rewarded, int coinsEarned, String appliedCode, String appliedStatus, boolean canApply,
                           int welcomeCoins, int pendingCoins, int myPendingCoins, boolean requireFirstOrder) {}

  /** One referral, for the admin. */
  public record ReferralRow(UUID id, String referrer, String referee, String code, String status, String source, int referrerCoins,
                    int refereeCoins, int welcomeCoins, Instant createdAt, Instant rewardedAt) {}

  private final JdbcClient jdbc;
  private final WalletService wallet;
  private final AuditService audit;
  private final Clock clock;

  /** Creates the service. */
  public ReferralService(JdbcClient jdbc, WalletService wallet, AuditService audit, Clock clock) {
    this.jdbc = jdbc;
    this.wallet = wallet;
    this.audit = audit;
    this.clock = clock;
  }

  // ---------- settings ----------
  /** The admin's settings. */
  public ReferralSettings settings() {
    return jdbc.sql("select enabled, referrer_coins, referee_coins, min_order_paise, max_per_month, join_days, welcome_coins, require_first_order from referral_setting where id = 1")
        .query((r, n) -> new ReferralSettings(r.getBoolean("enabled"), r.getInt("referrer_coins"), r.getInt("referee_coins"), r.getLong("min_order_paise"),
            r.getInt("max_per_month"), r.getInt("join_days"), r.getInt("welcome_coins"), r.getBoolean("require_first_order")))
        .single();
  }

  /** Saves the settings; 400 for numbers out of range. */
  @Transactional
  public ReferralSettings save(ReferralSettings s, UUID actor) {
    if (s.referrerCoins() < 0 || s.referrerCoins() > 100_000) throw ApiException.validation("referrerCoins", "0 to 100000");
    if (s.refereeCoins() < 0 || s.refereeCoins() > 100_000) throw ApiException.validation("refereeCoins", "0 to 100000");
    if (s.minOrderPaise() < 0 || s.minOrderPaise() > 100_000_000L) throw ApiException.validation("minOrderPaise", "0 to Rs 10,00,000");
    if (s.maxPerMonth() < 0 || s.maxPerMonth() > 1000) throw ApiException.validation("maxPerMonth", "0 (no limit) to 1000");
    if (s.joinDays() < 1 || s.joinDays() > 365) throw ApiException.validation("joinDays", "1 to 365");
    if (s.welcomeCoins() < 0 || s.welcomeCoins() > 100_000) throw ApiException.validation("welcomeCoins", "0 to 100000");
    jdbc.sql("""
            update referral_setting set enabled = :e, referrer_coins = :rc, referee_coins = :ec, min_order_paise = :m, max_per_month = :x,
              join_days = :d, welcome_coins = :w, require_first_order = :fo, updated_at = :now where id = 1""")
        .param("e", s.enabled()).param("rc", s.referrerCoins()).param("ec", s.refereeCoins()).param("m", s.minOrderPaise())
        .param("x", s.maxPerMonth()).param("d", s.joinDays()).param("w", s.welcomeCoins()).param("fo", s.firstOrderNeeded()).param("now", java.sql.Timestamp.from(clock.instant())).update();
    audit.log(actor, "UPDATE", "referral_setting", null, s.toString());
    return settings();
  }

  // ---------- the customer ----------
  /** The customer's code (made the first time) and how their referrals went. With the program off only {@code enabled = false}. */
  @Transactional
  public MyReferral mine(UUID userId) {
    ReferralSettings s = settings();
    if (!s.enabled()) return new MyReferral(false, "", 0, 0, 0, 0, 0, 0, 0, "", "", false, 0, 0, 0, true);
    String code = codeOf(userId);
    var counts = jdbc.sql("""
            select count(*) invited, count(*) filter (where status = 'REWARDED') rewarded, coalesce(sum(referrer_coins), 0) coins
            from referral where referrer_id = :u""").param("u", userId)
        .query((r, n) -> new int[] {r.getInt("invited"), r.getInt("rewarded"), r.getInt("coins")}).single();
    var applied = jdbc.sql("select code, status from referral where referee_id = :u").param("u", userId)
        .query((r, n) -> new String[] {r.getString("code"), r.getString("status")}).optional();
    boolean canApply = applied.isEmpty() && eligibleToApply(userId, s) == null;
    return new MyReferral(true, code, s.referrerCoins(), s.refereeCoins(), s.minOrderPaise(), s.joinDays(), counts[0], counts[1], counts[2],
        applied.map(a -> a[0]).orElse(""), applied.map(a -> a[1]).orElse(""), canApply, s.welcomeCoins(),
        (counts[0] - counts[1]) * s.referrerCoins(), // pending: comes when the friends' first orders are delivered, at today's numbers
        applied.isPresent() && "PENDING".equals(applied.get()[1]) ? s.refereeCoins() : 0, s.firstOrderNeeded());
  }

  /**
   * Enters a friend's code. 409 {@code REFERRAL_OFF}, {@code REFERRAL_ALREADY_APPLIED}, {@code REFERRAL_TOO_LATE} (joined more than
   * joinDays ago or already ordered); 400 for an unknown code or the customer's own.
   */
  @Transactional
  public MyReferral apply(UUID userId, String rawCode) { return apply(userId, rawCode, "CODE"); }

  /**
   * The same, saying how the code came: {@code LINK} when the app read it from the install link (Play Store), {@code CODE} when typed.
   * A welcome bonus set by the admin is given at once.
   */
  @Transactional
  public MyReferral apply(UUID userId, String rawCode, String rawSource) {
    String source = "LINK".equalsIgnoreCase(rawSource == null ? "" : rawSource.strip()) ? "LINK" : "CODE";
    ReferralSettings s = settings();
    if (!s.enabled()) throw ApiException.conflict("REFERRAL_OFF", "Refer and earn is not running right now", Map.of());
    String code = rawCode == null ? "" : rawCode.strip().toUpperCase(Locale.ROOT);
    if (code.isEmpty() || code.length() > 20) throw ApiException.validation("code", "type your friend's code");
    jdbc.sql("select id from users where id = :u for update").param("u", userId).query(UUID.class).optional(); // one apply at a time
    if (jdbc.sql("select count(*) from referral where referee_id = :u").param("u", userId).query(Integer.class).single() > 0) {
      throw ApiException.conflict("REFERRAL_ALREADY_APPLIED", "You have already used a friend's code", Map.of());
    }
    String why = eligibleToApply(userId, s);
    if (why != null) throw ApiException.conflict("REFERRAL_TOO_LATE", why, Map.of());
    UUID referrer = jdbc.sql("select user_id from referral_code where code = :c").param("c", code).query(UUID.class).optional()
        .orElseThrow(() -> ApiException.validation("code", "this code is not valid"));
    if (referrer.equals(userId)) throw ApiException.validation("code", "you cannot use your own code");
    UUID id = UUID.randomUUID();
    jdbc.sql("insert into referral (id, referee_id, referrer_id, code, source, welcome_coins, created_at) values (:id, :e, :r, :c, :s, :w, :now)")
        .param("id", id).param("e", userId).param("r", referrer).param("c", code).param("s", source).param("w", s.welcomeCoins())
        .param("now", java.sql.Timestamp.from(clock.instant())).update();
    wallet.creditReferral(userId, s.welcomeCoins(), null, "referral:welcome:" + id);
    if (!s.firstOrderNeeded()) give(s, id, referrer, userId, null); // the admin turned the first-order rule off: both get their coins now
    log.info("Referral code applied referee={} referrer={} source={} welcome={}", userId, referrer, source, s.welcomeCoins());
    return mine(userId);
  }

  /** Null when the customer may still enter a code, else the reason they cannot. */
  private String eligibleToApply(UUID userId, ReferralSettings s) {
    Instant joined = jdbc.sql("select created_at from users where id = :u").param("u", userId).query(java.sql.Timestamp.class).optional()
        .map(java.sql.Timestamp::toInstant).orElse(null);
    if (joined == null) return "Unknown account";
    if (joined.isBefore(clock.instant().minus(Duration.ofDays(s.joinDays())))) {
      return "A friend's code can be used only in the first " + s.joinDays() + " days after joining";
    }
    int orders = jdbc.sql("select count(*) from orders where user_id = :u and status not in ('CANCELLED','PAYMENT_PENDING')")
        .param("u", userId).query(Integer.class).single();
    if (orders > 0) return "A friend's code can be used only before your first order";
    return null;
  }

  /** The customer's code, made and saved the first time. */
  private String codeOf(UUID userId) {
    Optional<String> have = jdbc.sql("select code from referral_code where user_id = :u").param("u", userId).query(String.class).optional();
    if (have.isPresent()) return have.get();
    for (int attempt = 0; attempt < 20; attempt++) {
      StringBuilder c = new StringBuilder("VSM");
      for (int i = 0; i < 6; i++) c.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
      int n = jdbc.sql("insert into referral_code (user_id, code, created_at) values (:u, :c, now()) on conflict do nothing")
          .param("u", userId).param("c", c.toString()).update();
      if (n == 1) return c.toString();
      have = jdbc.sql("select code from referral_code where user_id = :u").param("u", userId).query(String.class).optional();
      if (have.isPresent()) return have.get(); // made at the same moment by another request
    }
    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "REFERRAL_CODE_FAILED", "Please try again");
  }

  // ---------- the reward ----------
  /** After an order is delivered or picked up: rewards a pending referral of its customer when this is a qualifying first order. */
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void on(OrderChanged e) {
    try {
      if (!OrderStatus.valueOf(e.status()).completesOrder()) return;
    } catch (IllegalArgumentException ignored) {
      return;
    }
    reward(e.userId(), e.orderId());
  }

  /** Gives the coins of a pending referral for this completed order, once. Returns true when coins were given now. */
  @Transactional
  public boolean reward(UUID refereeId, UUID orderId) {
    ReferralSettings s = settings();
    if (!s.enabled()) return false;
    var ref = jdbc.sql("select id, referrer_id from referral where referee_id = :u and status = 'PENDING' for update").param("u", refereeId)
        .query((r, n) -> new Object[] {r.getObject("id", UUID.class), r.getObject("referrer_id", UUID.class)}).optional();
    if (ref.isEmpty()) return false;
    UUID id = (UUID) ref.get()[0], referrer = (UUID) ref.get()[1];
    // the first completed order only, and big enough
    List<UUID> done = jdbc.sql("""
            select id from orders where user_id = :u and status in ('DELIVERED','PICKED_UP') order by placed_at, id limit 1""")
        .param("u", refereeId).query(UUID.class).list();
    if (done.isEmpty() || !done.getFirst().equals(orderId)) return false;
    long total = jdbc.sql("select total_paise from orders where id = :o").param("o", orderId).query(Long.class).single();
    if (total < s.minOrderPaise()) return false;
    give(s, id, referrer, refereeId, orderId);
    return true;
  }

  /** Gives both sides their coins for one referral (the friend's always; the sharer's within the monthly limit) and marks it rewarded. */
  private void give(ReferralSettings s, UUID id, UUID referrer, UUID refereeId, UUID orderId) {
    int referrerCoins = s.referrerCoins();
    if (s.maxPerMonth() > 0) {
      YearMonth m = YearMonth.now(clock.withZone(SHOP));
      Instant from = m.atDay(1).atStartOfDay(SHOP).toInstant();
      int thisMonth = jdbc.sql("select count(*) from referral where referrer_id = :r and status = 'REWARDED' and referrer_coins > 0 and rewarded_at >= :f")
          .param("r", referrer).param("f", java.sql.Timestamp.from(from)).query(Integer.class).single();
      if (thisMonth >= s.maxPerMonth()) referrerCoins = 0;
    }
    wallet.creditReferral(refereeId, s.refereeCoins(), orderId, "referral:referee:" + id);
    wallet.creditReferral(referrer, referrerCoins, orderId, "referral:referrer:" + id);
    jdbc.sql("""
            update referral set status = 'REWARDED', order_id = :o, referrer_coins = :rc, referee_coins = :ec, rewarded_at = :now where id = :id""")
        .param("o", orderId).param("rc", referrerCoins).param("ec", s.refereeCoins()).param("now", java.sql.Timestamp.from(clock.instant()))
        .param("id", id).update();
    log.info("Referral rewarded id={} referrer={} coins={} referee={} coins={}", id, referrer, referrerCoins, refereeId, s.refereeCoins());
  }

  // ---------- the admin's list ----------
  /** The newest referrals, at most 200. */
  public List<ReferralRow> recent() {
    return jdbc.sql("""
            select f.id, coalesce(nullif(a.name, ''), a.mobile, a.email) referrer, coalesce(nullif(b.name, ''), b.mobile, b.email) referee, f.code,
              f.status, f.source, f.referrer_coins, f.referee_coins, f.welcome_coins, f.created_at, f.rewarded_at
            from referral f join users a on a.id = f.referrer_id join users b on b.id = f.referee_id
            order by f.created_at desc limit 200""")
        .query((r, n) -> new ReferralRow(r.getObject("id", UUID.class), r.getString("referrer"), r.getString("referee"), r.getString("code"),
            r.getString("status"), r.getString("source"), r.getInt("referrer_coins"), r.getInt("referee_coins"), r.getInt("welcome_coins"),
            r.getTimestamp("created_at").toInstant(),
            Optional.ofNullable(r.getTimestamp("rewarded_at")).map(java.sql.Timestamp::toInstant).orElse(null)))
        .list();
  }
}
