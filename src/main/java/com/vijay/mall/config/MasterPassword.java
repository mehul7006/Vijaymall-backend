package com.vijay.mall.config;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.identity.domain.OtpHasher;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * The shop's master password: a second lock on the sensitive settings (payment, message and update credentials, see
 * {@link Settings.Def#sensitive()}). A signed-in admin who types it gets a token good for 15 minutes; without it those settings are neither
 * shown nor changed.
 *
 * <p>The password is chosen in the Windows installer, which stores only its PBKDF2 hash ({@code MASTER_PASSWORD_HASH}). An admin who knows
 * it can change it; the new hash is kept in the database together with the installer's hash it replaced, so typing a new password in the
 * installer (a forgotten password) wins over the older one in the database. With no password set anywhere nothing is locked.
 *
 * <p>Five wrong tries within 15 minutes, by anyone, close the lock for the rest of that time. Tokens live in memory: a restart locks again.
 */
@Service
public class MasterPassword {
  private static final Logger log = LoggerFactory.getLogger(MasterPassword.class);
  static final int MAX_WRONG = 5;
  static final Duration WINDOW = Duration.ofMinutes(15);
  static final Duration OPEN_FOR = Duration.ofMinutes(15);
  static final int MIN_LENGTH = 8;
  static final int MAX_LENGTH = 64;
  /** Row of {@code app_setting} with the changed password; not one of {@link Settings}, so no screen ever lists it. */
  static final String ROW = "security.masterPassword";
  private static final int ITERATIONS = 600_000;
  private static final int MAX_ITERATIONS = 5_000_000;
  private static final SecureRandom RANDOM = new SecureRandom();

  /** What unlocking gives back: the token to send as {@code X-Master-Token}, and until when it works. */
  public record Unlocked(String token, Instant expiresAt) {}

  private record Session(UUID admin, Instant expiresAt) {}

  private final AppSettingJpa jpa;
  private final AuditService audit;
  private final Clock clock;
  private final String installerHash;
  private final Map<String, Session> sessions = new ConcurrentHashMap<>();
  private final Deque<Instant> wrong = new ArrayDeque<>();

  /** Creates the service; {@code installerHash} is the hash written by the installer, blank when none was set. */
  public MasterPassword(AppSettingJpa jpa, AuditService audit, Clock clock, @Value("${app.master-password-hash:}") String installerHash) {
    this.jpa = jpa;
    this.audit = audit;
    this.clock = clock;
    this.installerHash = installerHash == null ? "" : installerHash.trim();
  }

  /** The hash in force, or "" when no master password was ever set. */
  private String hash() {
    String row = jpa.findById(ROW).map(e -> e.value).orElse("");
    int bar = row.indexOf('|');
    if (bar >= 0 && row.substring(0, bar).equals(installerHash)) return row.substring(bar + 1);
    return installerHash;
  }

  /** Whether a master password exists. When it does not, the sensitive settings are open to every admin. */
  public boolean configured() { return !hash().isEmpty(); }

  /**
   * Checks the password and opens the lock for this admin.
   * @throws ApiException 409 {@code MASTER_NOT_SET}, 403 {@code MASTER_WRONG} (with {@code triesLeft}) or 429 {@code MASTER_LOCKED_OUT}
   */
  public Unlocked unlock(UUID admin, String password) {
    verify(admin, password);
    Instant now = clock.instant();
    sessions.values().removeIf(s -> !s.expiresAt().isAfter(now));
    byte[] b = new byte[32];
    RANDOM.nextBytes(b);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    Session s = new Session(admin, now.plus(OPEN_FOR));
    sessions.put(digest(token), s);
    audit.log(admin, "MASTER_UNLOCK", "app_setting", ROW, "sensitive settings opened");
    return new Unlocked(token, s.expiresAt());
  }

  /** Whether this admin may see and change the sensitive settings with this token (always true while no master password is set). */
  public boolean open(UUID admin, String token) {
    if (token != null && !token.isBlank()) {
      Session s = sessions.get(digest(token));
      if (s != null && s.admin().equals(admin) && s.expiresAt().isAfter(clock.instant())) return true;
    }
    return !configured();
  }

  /** Closes the lock again before its time is up. */
  public void lock(String token) {
    if (token != null && !token.isBlank()) sessions.remove(digest(token));
  }

  /** Replaces the master password; every open lock closes. The current password is asked again. */
  public void change(UUID admin, String current, String next) {
    verify(admin, current);
    if (next == null || next.length() < MIN_LENGTH || next.length() > MAX_LENGTH) {
      throw ApiException.validation("next", "must be " + MIN_LENGTH + " to " + MAX_LENGTH + " characters");
    }
    SettingEntity e = jpa.findById(ROW).orElseGet(SettingEntity::new);
    e.name = ROW;
    e.value = installerHash + "|" + hash(next, ITERATIONS);
    e.secret = false; // already a one-way hash
    e.updatedAt = clock.instant();
    e.updatedBy = admin;
    jpa.save(e);
    sessions.clear();
    audit.log(admin, "MASTER_CHANGE", "app_setting", ROW, "master password changed");
  }

  private void verify(UUID admin, String password) {
    String stored = hash();
    if (stored.isEmpty()) throw ApiException.conflict("MASTER_NOT_SET", "No master password is set. Run the installer on the main PC to set one.", Map.of());
    synchronized (wrong) { // one check at a time, so tries cannot be raced past the limit
      Instant now = clock.instant();
      while (!wrong.isEmpty() && !wrong.peekFirst().isAfter(now.minus(WINDOW))) wrong.pollFirst();
      if (wrong.size() >= MAX_WRONG) {
        long wait = Math.max(1, Duration.between(now, wrong.peekFirst().plus(WINDOW)).toSeconds());
        throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "MASTER_LOCKED_OUT", "Too many wrong tries. Try again in " + (wait / 60 + 1) + " minutes.",
            Map.of("retryAfterSeconds", wait));
      }
      if (!matches(password == null ? "" : password, stored)) {
        wrong.addLast(now);
        log.warn("Wrong master password actor={} tries={}", admin, wrong.size());
        audit.log(admin, "MASTER_WRONG", "app_setting", ROW, "wrong master password");
        throw new ApiException(HttpStatus.FORBIDDEN, "MASTER_WRONG", "Wrong master password", Map.of("triesLeft", MAX_WRONG - wrong.size()));
      }
      wrong.clear();
    }
  }

  // ---------- hashing: pbkdf2:<iterations>:<salt base64>:<hash base64> ----------
  /** Hashes a password in the form the installer also writes. */
  static String hash(String password, int iterations) {
    byte[] salt = new byte[16];
    RANDOM.nextBytes(salt);
    return "pbkdf2:" + iterations + ":" + Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(derive(password, salt, iterations, 32));
  }

  /** Whether {@code password} gives {@code stored}; a damaged stored value matches nothing. */
  static boolean matches(String password, String stored) {
    String[] p = stored.split(":");
    if (p.length != 4 || !"pbkdf2".equals(p[0]) || password.isEmpty() || password.length() > MAX_LENGTH) return false;
    try {
      int n = Integer.parseInt(p[1]);
      byte[] want = Base64.getDecoder().decode(p[3]);
      if (n < 1 || n > MAX_ITERATIONS || want.length < 16) return false;
      return MessageDigest.isEqual(want, derive(password, Base64.getDecoder().decode(p[2]), n, want.length));
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static byte[] derive(String password, byte[] salt, int iterations, int bytes) {
    try {
      return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(password.toCharArray(), salt, iterations, bytes * 8)).getEncoded();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("password hashing is not available", e);
    }
  }

  private static String digest(String token) { return OtpHasher.sha256Hex(token); }
}
