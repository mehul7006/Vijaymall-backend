package com.vijay.mall.pos.api;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.pos.app.DayCloseService;
import com.vijay.mall.pos.app.ShiftService;
import com.vijay.mall.pos.app.ShiftService.ShiftView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Cash drawer control: cashiers open and close their own shift; the admin reads everyone's. */
@RestController
@RequestMapping("/api/v1")
public class PosShiftController {
  /**
   * Request body for opening a shift. Old style: only {@code openingFloatPaise}, the cash already in the drawer. New style adds {@code openingMode}:
   * CARRY_FORWARD (start from the last closing; send 0 for the amount), ZERO, or CUSTOM (start from {@code openingFloatPaise}); an optional signed
   * {@code adjustmentPaise} (addition or deduction) on top; and a {@code note}, required when the result is not the last closing.
   */
  public record OpenBody(@Min(0) long openingFloatPaise, String openingMode, Long adjustmentPaise, String note) {
    /** The old body with only the float. */
    public OpenBody(long openingFloatPaise) { this(openingFloatPaise, null, null, null); }
  }

  /**
   * Request body for closing a shift: the cash counted in the drawer, in paise, and a note that is required when it
   * differs from the expected cash.
   */
  public record CloseBody(@Min(0) long countedCashPaise, String note) {}

  private final ShiftService shifts;
  private final DayCloseService dayClose;

  /**
   * Creates the controller.
   *
   * @param shifts shift service
   * @param dayClose end-of-day report
   */
  public PosShiftController(ShiftService shifts, DayCloseService dayClose) {
    this.shifts = shifts;
    this.dayClose = dayClose;
  }

  /**
   * Opens the calling cashier's shift with the opening float (201). Answers 409 {@code SHIFT_ALREADY_OPEN} if one is
   * already open.
   */
  @PostMapping("/pos/shifts/open")
  @ResponseStatus(HttpStatus.CREATED)
  public ShiftView open(@Valid @RequestBody OpenBody b) {
    return shifts.open(CurrentUser.id(), new ShiftService.OpenRequest(b.openingMode(), b.openingFloatPaise(), b.adjustmentPaise(), b.note()));
  }

  /**
   * What to show when the cashier starts a new day: the cash the last shift closed with and the ways to begin (carry it forward, start from zero, or a
   * typed amount, each with an optional addition or deduction). Answers 200 even when nothing was ever closed ({@code lastClosingPaise} null).
   */
  @GetMapping("/pos/shifts/opening-options")
  public ShiftService.OpeningOptions openingOptions() { return shifts.openingOptions(); }

  /** 404 when the cashier has no open shift. */
  @GetMapping("/pos/shifts/current")
  public ShiftView current() { return shifts.current(CurrentUser.id()); }

  /**
   * Closes the calling cashier's shift with the counted cash. Answers 422 {@code VARIANCE_NEEDS_NOTE} when the count
   * differs from the expected cash and no note is given, and 404 when no shift is open.
   */
  @GetMapping("/pos/shifts/current/summary")
  public ShiftService.ShiftSummary currentSummary() { return shifts.summary(CurrentUser.id(), CurrentUser.isAdmin(), null); }

  /** The summary of one shift (a cashier: only their own; an admin: any). Used to show the closed shift's figures. */
  @GetMapping("/pos/shifts/{id}/summary")
  public ShiftService.ShiftSummary summary(@PathVariable UUID id) { return shifts.summary(CurrentUser.id(), CurrentUser.isAdmin(), id); }

  /**
   * Closes the calling cashier's shift with the counted cash. Answers 422 {@code VARIANCE_NEEDS_NOTE} when the count
   * differs from the expected cash and no note is given, and 404 when no shift is open.
   */  @PostMapping("/pos/shifts/close")
  public ShiftView close(@Valid @RequestBody CloseBody b) { return shifts.close(CurrentUser.id(), b.countedCashPaise(), b.note()); }

  /**
   * The end-of-day report for the whole shop (all cashiers): every money-in and money-out entry of the day oldest first (bills, credit repayments, online
   * orders, expenses, supplier payments, refunds, hand-entered movements), the totals by category and by payment mode, the cash drawer step by step
   * (opening + cash in - cash out = expected, then counted and the difference) and the shifts with how each was opened and closed. {@code date}
   * defaults to today (India time). Show it right after the cashier closes the day.
   */
  @GetMapping("/pos/reports/day-close")
  public DayCloseService.DayClose dayClose(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
    return dayClose.report(date);
  }

  /** The same report as plain text for a thermal printer (width 32 or 48). */
  @GetMapping("/pos/reports/day-close/receipt")
  public PosController.Receipt dayCloseReceipt(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                               @RequestParam(defaultValue = "32") int width) {
    int w = width >= 48 ? 48 : 32;
    return new PosController.Receipt(w, dayClose.text(date, w));
  }

  /** Admin only (see SecurityConfig: everything under /admin). */
  @GetMapping("/admin/pos/shifts")
  public Page<ShiftView> list(@RequestParam(required = false) UUID cashierId, @RequestParam(defaultValue = "0") int page,
                              @RequestParam(defaultValue = "20") int size) {
    return shifts.list(cashierId, page, size);
  }
}
