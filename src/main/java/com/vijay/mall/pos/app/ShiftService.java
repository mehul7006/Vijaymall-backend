package com.vijay.mall.pos.app;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.pos.domain.Money;
import com.vijay.mall.pos.infra.DayCloseRepository;
import com.vijay.mall.pos.infra.DayCloseRepository.LastClosing;
import com.vijay.mall.pos.infra.PosReportRepository;
import com.vijay.mall.pos.infra.PosShiftRepository.Shift;
import com.vijay.mall.pos.infra.PosShiftRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Cash control for the counter. A cashier opens a shift with the float already in the drawer and closes it with the
 * cash counted. Expected cash = float + cash received for bills - cash refunded + cash taken as credit repayments, all
 * by that cashier since the shift opened, - cash expenses and supplier payments paid from a cash account + cash hand-added to a cash account
 * (those three belong to the shop, whoever entered them). The difference is stored, so a missing or extra amount is never lost.
 * A new day starts from the last closing, from zero or from a typed amount, with an addition or a deduction on top; the choice is kept on the shift.
 */
@Service
public class ShiftService {
  /** expectedCashPaise and variancePaise are live while the shift is open (variance then only counts once closed). */
  public record ShiftView(UUID id, UUID cashierId, Instant openedAt, long openingFloatPaise, Instant closedAt,
                          long expectedCashPaise, Long countedCashPaise, Long variancePaise, String note, boolean open,
                          String openingMode, long openingAdjustmentPaise, Long previousClosingPaise, String openingNote) {}

  /** The ways to start a shift. */
  public static final java.util.Set<String> OPENING_MODES = java.util.Set.of("CARRY_FORWARD", "ZERO", "CUSTOM");

  /**
   * What the open-shift screen offers: the cash the last shift closed with (null when no shift was ever closed), when and by whom, and the
   * ways to start. {@code suggestedMode} is CARRY_FORWARD when there is a last closing, else CUSTOM.
   */
  public record OpeningOptions(Long lastClosingPaise, Instant lastClosedAt, String lastClosedBy, String suggestedMode, java.util.List<String> modes) {}

  /**
   * How the cashier chose to start.
   * @param mode CARRY_FORWARD (start from the last closing), ZERO, or CUSTOM (start from {@code amountPaise}); null = old style: CUSTOM, no note needed
   * @param amountPaise the typed amount (CUSTOM only)
   * @param adjustmentPaise an addition (positive) or a deduction (negative) on top of the starting amount; null = none
   * @param note why the opening cash differs from the last closing (required when it does, except in the old style)
   */
  public record OpenRequest(String mode, long amountPaise, Long adjustmentPaise, String note) {}

  /** Longest note accepted when closing a shift, in characters. */
  static final int MAX_NOTE = 200;

  private final PosShiftRepository shifts;
  private final PosReportRepository report;
  private final DayCloseRepository day;
  private final AuditService audit;
  private final Clock clock;

  /** Creates the service. */
  public ShiftService(PosShiftRepository shifts, PosReportRepository report, DayCloseRepository day, AuditService audit, Clock clock) {
    this.shifts = shifts;
    this.report = report;
    this.day = day;
    this.audit = audit;
    this.clock = clock;
  }

  /** Cash that should be in the drawer for this cashier from the shift's start until {@code to}. */
  private long expectedCash(Shift s, Instant to) {
    Map<String, Long> paid = report.paidByMode(s.openedAt(), to, s.cashierId());
    Map<String, Long> refunded = report.refundedByMode(s.openedAt(), to, s.cashierId());
    Map<String, Long> recovered = report.creditRecoveredByMode(s.openedAt(), to, s.cashierId());
    return s.openingFloatPaise() + paid.getOrDefault("CASH", 0L) - refunded.getOrDefault("CASH", 0L)
        + recovered.getOrDefault("CASH", 0L) - day.drawerCashOut(s.openedAt(), to) + day.drawerOtherCashIn(s.openedAt(), to);
  }

  private ShiftView view(Shift s) {
    long expected = s.open() ? expectedCash(s, clock.instant().plusSeconds(1)) : s.expectedCashPaise();
    var o = day.opening(s.id());
    return new ShiftView(s.id(), s.cashierId(), s.openedAt(), s.openingFloatPaise(), s.closedAt(), expected, s.countedCashPaise(),
        s.variancePaise(), s.note(), s.open(), o.map(DayCloseRepository.Opening::mode).orElse("CUSTOM"),
        o.map(DayCloseRepository.Opening::adjustmentPaise).orElse(0L), o.map(DayCloseRepository.Opening::previousClosingPaise).orElse(null),
        o.map(DayCloseRepository.Opening::note).orElse(""));
  }

  /** What the open-shift screen shows before the cashier chooses how to start the day. */
  @Transactional(readOnly = true)
  public OpeningOptions openingOptions() {
    Optional<LastClosing> last = day.lastClosing();
    return new OpeningOptions(last.map(LastClosing::countedCashPaise).orElse(null), last.map(LastClosing::closedAt).orElse(null),
        last.map(LastClosing::cashierName).orElse(null), last.isPresent() ? "CARRY_FORWARD" : "CUSTOM", java.util.List.of("CARRY_FORWARD", "ZERO", "CUSTOM"));
  }

  /**
   * Opens a shift with the cash float already in the drawer (old style: a typed amount, no questions asked).
   *
   * @param openingFloatPaise cash in the drawer at the start, in paise (not negative)
   * @throws ApiException 409 {@code SHIFT_ALREADY_OPEN} if the cashier already has one
   */
  @Transactional
  public ShiftView open(UUID cashierId, long openingFloatPaise) { return open(cashierId, new OpenRequest(null, openingFloatPaise, null, null)); }

  /**
   * Opens a shift, starting the day's cash from the last closing, from zero or from a typed amount, plus or minus an adjustment.
   *
   * @throws ApiException 400 on a bad mode, a negative amount or a result below zero; 409 {@code SHIFT_ALREADY_OPEN}; 422 {@code OPENING_NEEDS_NOTE} when the
   *     opening cash is not the last closing and no reason is given
   */
  @Transactional
  public ShiftView open(UUID cashierId, OpenRequest r) {
    if (r.amountPaise() < 0) throw ApiException.validation("openingFloatPaise", "must not be negative");
    boolean legacy = r.mode() == null || r.mode().isBlank();
    String mode = legacy ? "CUSTOM" : r.mode().strip().toUpperCase(Locale.ROOT);
    if (!OPENING_MODES.contains(mode)) throw ApiException.validation("openingMode", "CARRY_FORWARD, ZERO or CUSTOM");
    String note = r.note() == null ? "" : r.note().strip();
    if (note.length() > MAX_NOTE) throw ApiException.validation("note", "must be at most " + MAX_NOTE + " characters");
    long adjustment = r.adjustmentPaise() == null ? 0 : r.adjustmentPaise();
    if (Math.abs(adjustment) > 10_000_000_000L) throw ApiException.validation("adjustmentPaise", "is too large");
    if (shifts.open(cashierId).isPresent()) throw alreadyOpen();

    Optional<LastClosing> last = day.lastClosing();
    long base = switch (mode) {
      case "CARRY_FORWARD" -> last.orElseThrow(() -> ApiException.validation("openingMode", "there is no earlier closing to carry forward: choose ZERO or CUSTOM"))
          .countedCashPaise();
      case "ZERO" -> 0L;
      default -> r.amountPaise();
    };
    long opening = base + adjustment;
    if (opening < 0) throw ApiException.validation("adjustmentPaise", "the deduction is more than the starting amount");
    Long previous = last.map(LastClosing::countedCashPaise).orElse(null);
    if (!legacy && previous != null && opening != previous && note.isEmpty()) {
      throw ApiException.unprocessable("OPENING_NEEDS_NOTE", "The drawer starts at Rs " + Money.plain(opening) + " but the last closing was Rs "
          + Money.plain(previous) + ": write the reason", Map.of("previousClosingPaise", previous, "openingPaise", opening));
    }
    try {
      Shift s = shifts.insert(cashierId, opening, clock.instant());
      day.saveOpening(s.id(), mode, base, adjustment, previous, note);
      audit.log(cashierId, "SHIFT_OPEN", "pos_shift", s.id(), "mode=" + mode + " base=" + base + " adjustment=" + adjustment + " opening=" + opening);
      return view(s);
    } catch (DataIntegrityViolationException e) {
      throw alreadyOpen(); // two opens at the same moment: the unique index lets only one win
    }
  }

  private static ApiException alreadyOpen() {
    return ApiException.conflict("SHIFT_ALREADY_OPEN", "You already have an open shift: close it first", Map.of());
  }

  /** The cashier's open shift, or 404 when none is open. */
  @Transactional(readOnly = true)
  public ShiftView current(UUID cashierId) {
    return view(shifts.open(cashierId).orElseThrow(() -> ApiException.notFound("Open shift")));
  }

  /** Whether the cashier currently has an open shift. */
  @Transactional(readOnly = true)
  public boolean hasOpenShift(UUID cashierId) { return shifts.open(cashierId).isPresent(); }

  /** Selling is refused until the cashier has opened a shift (only when the shop switches that rule on). */
  public void requireOpen(UUID cashierId) {
    if (!hasOpenShift(cashierId)) {
      throw ApiException.unprocessable("SHIFT_NOT_OPEN", "Open your shift (count the drawer) before billing", Map.of());
    }
  }

  /** Closes the shift with the counted cash. A difference to the expected amount needs a written reason. */
  @Transactional
  public ShiftView close(UUID cashierId, long countedCashPaise, String note) {
    if (countedCashPaise < 0) throw ApiException.validation("countedCashPaise", "must not be negative");
    String text = note == null ? "" : note.strip();
    if (text.length() > MAX_NOTE) throw ApiException.validation("note", "must be at most " + MAX_NOTE + " characters");
    Shift s = shifts.open(cashierId).orElseThrow(() -> ApiException.notFound("Open shift"));
    Instant now = clock.instant();
    long expected = expectedCash(s, now.plusSeconds(1));
    if (countedCashPaise != expected && text.isEmpty()) {
      throw ApiException.unprocessable("VARIANCE_NEEDS_NOTE", "The drawer is " + (countedCashPaise > expected ? "over" : "short")
          + " by Rs " + Money.plain(Math.abs(countedCashPaise - expected)) + ": write the reason",
          Map.of("expectedCashPaise", expected, "countedCashPaise", countedCashPaise));
    }
    shifts.close(s.id(), now, expected, countedCashPaise, text);
    audit.log(cashierId, "SHIFT_CLOSE", "pos_shift", s.id(), "expected=" + expected + " counted=" + countedCashPaise);
    return view(shifts.find(s.id()).orElseThrow());
  }

  /** Admin view of past shifts, newest first; cashierId null means everyone. */
  @Transactional(readOnly = true)
  public Page<ShiftView> list(UUID cashierId, int page, int size) {
    Page<Shift> p = shifts.page(cashierId, Math.max(0, page), Page.clampSize(size));
    return p.withItems(p.items().stream().map(this::view).toList());
  }
}
