package com.vijay.mall.pos.app;

import io.swagger.v3.oas.annotations.media.Schema;
import com.vijay.mall.pos.domain.InvoiceNumbers;
import com.vijay.mall.pos.domain.Money;
import com.vijay.mall.pos.infra.DayCloseRepository;
import com.vijay.mall.pos.infra.DayCloseRepository.Entry;
import com.vijay.mall.pos.infra.DayCloseRepository.ShiftRow;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The end-of-day report the cashier sees after closing the day: every money-in and money-out entry of the day in one list (bills, credit
 * repayments, online orders, expenses, supplier payments, refunds, hand-entered movements), the totals, the cash drawer worked out step by step, and the
 * shifts with how each was opened and closed. Days run midnight to midnight, India time.
 */
@Service
public class DayCloseService {
  /** Categories whose cash/not-cash is decided by the payment mode of the line (the others by the money account's kind). */
  private static final Set<String> BY_MODE = Set.of("SALE", "CREDIT_REPAYMENT", "REFUND");
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(InvoiceNumbers.SHOP_ZONE);
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd-MM-yyyy");

  /**
   * Totals of the day. {@code salesPaise} is the value of the bills (including what was sold on credit); {@code creditGivenPaise} the part not paid yet.
   * {@code inByCategory}, {@code outByCategory} and {@code inByMode} add up to {@code totalInPaise} and {@code totalOutPaise}.
   */
  @Schema(name = "DayCloseSummary")
  public record Summary(long bills, long salesPaise, long creditGivenPaise, long totalInPaise, long totalOutPaise, long netPaise,
                        Map<String, Long> inByCategory, Map<String, Long> outByCategory, Map<String, Long> inByMode) {}

  /**
   * The drawer, step by step. {@code expectedClosingPaise} = opening + between shifts + cash in - cash out. {@code betweenShiftsPaise} is cash put in
   * (positive) or taken out (negative) when a new shift opened with a different amount than the last one closed with. {@code countedPaise} and
   * {@code variancePaise} are known once every shift of the day is closed (null before). {@code nextOpeningSuggestionPaise} is what the next day should
   * start from: the counted cash.
   */
  @Schema(name = "DayCloseDrawer")
  public record Drawer(long openingPaise, long cashInPaise, long cashOutPaise, long betweenShiftsPaise, long expectedClosingPaise, Long countedPaise,
                       Long variancePaise, long nextOpeningSuggestionPaise) {}

  /** The whole report. {@code entries} are oldest first. */
  public record DayClose(LocalDate date, Summary summary, Drawer drawer, List<ShiftRow> shifts, List<Entry> entries) {}

  private final DayCloseRepository repo;
  private final PosReportService sales;
  private final ShiftService shiftsCash;
  private final Clock clock;

  /** Creates the service. */
  public DayCloseService(DayCloseRepository repo, PosReportService sales, ShiftService shiftsCash, Clock clock) {
    this.repo = repo;
    this.sales = sales;
    this.shiftsCash = shiftsCash;
    this.clock = clock;
  }

  /** The report of {@code date} (null = today, shop time). */
  @Transactional(readOnly = true)
  public DayClose report(LocalDate date) {
    LocalDate d = date == null ? clock.instant().atZone(InvoiceNumbers.SHOP_ZONE).toLocalDate() : date;
    Instant from = d.atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant();
    Instant to = d.plusDays(1).atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant();
    List<Entry> entries = repo.entries(from, to);
    List<ShiftRow> shifts = repo.shifts(from, to);
    var day = sales.day(d, null);

    Map<String, Long> inCat = new LinkedHashMap<>();
    Map<String, Long> outCat = new LinkedHashMap<>();
    Map<String, Long> inMode = new LinkedHashMap<>();
    long in = 0;
    long out = 0;
    long cashIn = 0;
    long cashOut = 0;
    for (Entry e : entries) {
      boolean isIn = "IN".equals(e.direction());
      (isIn ? inCat : outCat).merge(e.category(), e.amountPaise(), Long::sum);
      if (isIn) {
        in += e.amountPaise();
        inMode.merge(e.mode() == null ? "OTHER" : e.mode().toUpperCase(java.util.Locale.ROOT), e.amountPaise(), Long::sum);
      } else {
        out += e.amountPaise();
      }
      if (isCash(e)) {
        if (isIn) cashIn += e.amountPaise(); else cashOut += e.amountPaise();
      }
    }
    Drawer drawer = drawer(shifts, from, to, cashIn, cashOut);
    Summary summary = new Summary(day.bills(), day.salesPaise(), day.creditGivenPaise(), in, out, in - out, inCat, outCat, inMode);
    return new DayClose(d, summary, drawer, shifts, entries);
  }

  /**
   * The day's drawer across all of its shifts.
   * <ul>
   *   <li>Opening: the first shift's opening, or, for a shift opened the day before, the cash its drawer should have held at midnight.</li>
   *   <li>Between shifts: each later shift's opening minus the cash counted by the shift it took over from (the last one closed before it opened and not
   *   taken over yet), so money the owner took out or put in between shifts is not a shortage. A drawer opened while another is still open brings
   *   its whole opening.</li>
   *   <li>Counted: the sum of the drawers nobody took over (the drawers as they stand at the end), known only once every shift of the day is closed.</li>
   * </ul>
   */
  Drawer drawer(List<ShiftRow> shifts, Instant from, Instant to, long cashIn, long cashOut) {
    if (shifts.isEmpty()) return new Drawer(0, cashIn, cashOut, 0, cashIn - cashOut, null, null, cashIn - cashOut);
    ShiftRow first = shifts.getFirst();
    long opening = first.openedAt().isBefore(from)
        ? shiftsCash.expectedCash(first.id(), first.cashierId(), first.openedAt(), first.openingFloatPaise(), from)
        : first.openingFloatPaise();
    long between = 0;
    java.util.Set<java.util.UUID> takenOver = new java.util.HashSet<>();
    for (int i = 1; i < shifts.size(); i++) {
      ShiftRow s = shifts.get(i);
      ShiftRow prev = null;
      for (int j = 0; j < i; j++) {
        ShiftRow c = shifts.get(j);
        if (c.closedAt() != null && c.countedCashPaise() != null && !c.closedAt().isAfter(s.openedAt()) && !takenOver.contains(c.id())
            && (prev == null || c.closedAt().isAfter(prev.closedAt()))) {
          prev = c;
        }
      }
      if (prev != null) {
        takenOver.add(prev.id());
        between += s.openingFloatPaise() - prev.countedCashPaise();
      } else {
        between += s.openingFloatPaise();
      }
    }
    long expected = opening + between + cashIn - cashOut;
    boolean allClosed = shifts.stream().allMatch(s -> s.closedAt() != null && s.countedCashPaise() != null && s.closedAt().isBefore(to));
    Long counted = allClosed ? shifts.stream().filter(s -> !takenOver.contains(s.id())).mapToLong(ShiftRow::countedCashPaise).sum() : null;
    return new Drawer(opening, cashIn, cashOut, between, expected, counted, counted == null ? null : counted - expected, counted == null ? expected : counted);
  }

  /** Whether the entry moved cash in the drawer: by mode for bills, repayments and refunds, else by the kind of money account. */
  static boolean isCash(Entry e) {
    return BY_MODE.contains(e.category()) ? "CASH".equalsIgnoreCase(e.mode()) : "CASH".equals(e.accountKind());
  }

  /**
   * The report as plain text for a thermal printer ({@code width} 32 or 48 characters): totals first, then the drawer, then every entry.
   */
  public String text(LocalDate date, int width) {
    int w = width >= 48 ? 48 : 32;
    DayClose r = report(date);
    StringBuilder sb = new StringBuilder();
    String rule = "-".repeat(w);
    sb.append(center("DAY CLOSE REPORT", w)).append('\n').append(center(DAY.format(r.date()), w)).append('\n').append(rule).append('\n');
    line(sb, "Bills", String.valueOf(r.summary().bills()), w);
    line(sb, "Sales", rs(r.summary().salesPaise()), w);
    line(sb, "On credit", rs(r.summary().creditGivenPaise()), w);
    sb.append(rule).append('\n').append("MONEY IN\n");
    r.summary().inByCategory().forEach((k, v) -> line(sb, label(k), rs(v), w));
    line(sb, "Total in", rs(r.summary().totalInPaise()), w);
    sb.append(rule).append('\n').append("MONEY OUT\n");
    r.summary().outByCategory().forEach((k, v) -> line(sb, label(k), rs(v), w));
    line(sb, "Total out", rs(r.summary().totalOutPaise()), w);
    sb.append(rule).append('\n');
    line(sb, "NET", rs(r.summary().netPaise()), w);
    sb.append(rule).append('\n').append("CASH DRAWER\n");
    Drawer d = r.drawer();
    line(sb, "Opening", rs(d.openingPaise()), w);
    if (d.betweenShiftsPaise() != 0) line(sb, "+/- Between shifts", rs(d.betweenShiftsPaise()), w);
    line(sb, "+ Cash in", rs(d.cashInPaise()), w);
    line(sb, "- Cash out", rs(d.cashOutPaise()), w);
    line(sb, "Expected", rs(d.expectedClosingPaise()), w);
    if (d.countedPaise() != null) {
      line(sb, "Counted", rs(d.countedPaise()), w);
      line(sb, "Difference", rs(d.variancePaise()), w);
    }
    line(sb, "Next day starts", rs(d.nextOpeningSuggestionPaise()), w);
    sb.append(rule).append('\n').append("ENTRIES\n");
    for (Entry e : r.entries()) {
      String sign = "IN".equals(e.direction()) ? "+" : "-";
      String head = TIME.format(e.at()) + " " + e.description() + (e.mode() == null ? "" : " [" + e.mode() + "]");
      line(sb, head, sign + rs(e.amountPaise()), w);
    }
    return sb.toString();
  }

  private static String rs(long paise) { return (paise < 0 ? "-" : "") + Money.plain(Math.abs(paise)); }

  private static String label(String category) {
    return switch (category) {
      case "SALE" -> "Counter sales";
      case "CREDIT_REPAYMENT" -> "Credit repayments";
      case "ONLINE_ORDER" -> "Online orders";
      case "OTHER_IN" -> "Other money in";
      case "SUPPLIER_REFUND" -> "Supplier refunds";
      case "REFUND" -> "Refunds";
      case "EXPENSE" -> "Expenses";
      case "SUPPLIER_PAYMENT" -> "Supplier payments";
      case "OTHER_OUT" -> "Other money out";
      default -> category;
    };
  }

  private static String center(String s, int w) { return " ".repeat(Math.max(0, (w - s.length()) / 2)) + s; }

  /** Left text, right amount; a long left text is cut so the amount always fits and is wrapped onto the same line. */
  private static void line(StringBuilder sb, String left, String right, int w) {
    int room = w - right.length() - 1;
    String l = left.length() > room ? left.substring(0, Math.max(0, room)) : left;
    sb.append(l).append(" ".repeat(Math.max(1, w - l.length() - right.length()))).append(right).append('\n');
  }
}
