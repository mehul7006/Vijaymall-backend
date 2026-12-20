package com.vijay.mall.payment.app;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.export.ReportDoc;
import com.vijay.mall.common.export.ReportExports;
import com.vijay.mall.payment.infra.BankReportRepository;
import com.vijay.mall.payment.infra.BankReportRepository.BookRow;
import com.vijay.mall.payment.infra.MoneyAccountRepository;
import com.vijay.mall.pos.app.ShopService;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * An account's statement like a bank passbook: day by day, each day's opening balance, every credit (money in) and debit (money out) with
 * the running balance, and the closing balance, which is the next day's opening. Also sets a day's opening balance to the real bank figure
 * by posting a balance correction for the difference.
 */
@Service
public class BankStatementService {
  private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
  static final int MAX_DAYS = 400;
  static final int MAX_LINES = 20_000;
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd-MM-yyyy");
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("hh:mm a").withZone(IST);

  /** One line: {@code creditPaise} is money in, {@code debitPaise} money out (one of them is 0). */
  @Schema(name = "BankStatementLine")
  public record Line(Instant at, String type, String source, String particulars, long creditPaise, long debitPaise, long balancePaise) {}

  /** One day: its opening balance, its lines and its closing balance. */
  @Schema(name = "BankStatementDay")
  public record Day(LocalDate date, long openingPaise, long creditPaise, long debitPaise, long closingPaise, List<Line> lines) {}

  /** The statement of {@code from}..{@code to}; {@code cut} when there were more than 20,000 lines (the rest are left out). */
  @Schema(name = "BankStatement")
  public record Statement(UUID accountId, String accountName, String kind, String identifier, LocalDate from, LocalDate to, long openingPaise,
                          long creditPaise, long debitPaise, long closingPaise, List<Day> days, boolean cut) {}

  /** What setting a day's opening balance did; {@code entry} is null when the balance already matched. */
  @Schema(name = "OpeningBalanceResult")
  public record OpeningResult(LocalDate date, long beforePaise, long afterPaise, MoneyAccountRepository.Entry entry) {}

  private final BankReportRepository book;
  private final MoneyAccountService accounts;
  private final ShopService shop;
  private final Clock clock;

  BankStatementService(BankReportRepository book, MoneyAccountService accounts, ShopService shop, Clock clock) {
    this.book = book;
    this.accounts = accounts;
    this.shop = shop;
    this.clock = clock;
  }

  private LocalDate today() { return LocalDate.ofInstant(clock.instant(), IST); }

  private static Instant start(LocalDate d) { return d.atStartOfDay(IST).toInstant(); }

  /**
   * The statement of an account; with no dates, today; with only {@code from}, up to today.
   * @throws ApiException 400 when from is after to or the range is longer than 400 days; 404 for an unknown account
   */
  public Statement statement(UUID accountId, LocalDate from, LocalDate to) {
    var acc = accounts.get(accountId);
    LocalDate t = to != null ? to : from != null && from.isAfter(today()) ? from : today();
    LocalDate f = from != null ? from : t;
    if (f.isAfter(t)) throw ApiException.validation("from", "must not be after to");
    if (ChronoUnit.DAYS.between(f, t) >= MAX_DAYS) throw ApiException.validation("to", "at most " + MAX_DAYS + " days at a time");
    long opening = book.openingBalance(accountId, start(f));
    List<BookRow> rows = book.lines(accountId, start(f), start(t.plusDays(1)), opening, MAX_LINES);
    boolean cut = rows.size() > MAX_LINES;
    if (cut) rows = rows.subList(0, MAX_LINES);

    List<Day> days = new ArrayList<>();
    long balance = opening, totalIn = 0, totalOut = 0;
    int i = 0;
    for (LocalDate d = f; !d.isAfter(t); d = d.plusDays(1)) {
      Instant end = start(d.plusDays(1));
      long dayOpening = balance, in = 0, out = 0;
      List<Line> lines = new ArrayList<>();
      while (i < rows.size() && rows.get(i).at().isBefore(end)) {
        BookRow r = rows.get(i++);
        boolean credit = "IN".equals(r.direction());
        if (credit) in += r.amountPaise();
        else out += r.amountPaise();
        balance = r.balancePaise();
        lines.add(new Line(r.at(), r.type(), r.sourceType(), r.description() == null ? "" : r.description(), credit ? r.amountPaise() : 0,
            credit ? 0 : r.amountPaise(), r.balancePaise()));
      }
      totalIn += in;
      totalOut += out;
      days.add(new Day(d, dayOpening, in, out, balance, lines));
    }
    return new Statement(accountId, acc.name(), acc.kind(), acc.identifier(), f, t, opening, totalIn, totalOut, balance, days, cut);
  }

  /**
   * Makes the account's balance at the start of {@code date} (today when null) equal to {@code balancePaise}, the figure in the real bank
   * passbook, by adding a "Balance correction" entry for the difference just before that day starts. Every later day moves with it.
   * @throws ApiException 400 for a future date or an amount out of range
   */
  @Transactional
  public OpeningResult setOpening(UUID actor, UUID accountId, LocalDate date, long balancePaise, String note) {
    accounts.get(accountId);
    LocalDate d = date == null ? today() : date;
    if (d.isAfter(today())) throw ApiException.validation("date", "must not be in the future");
    if (Math.abs(balancePaise) > MoneyAccountService.MAX_ENTRY_PAISE) throw ApiException.validation("balancePaise", "too large");
    String extra = note == null ? "" : note.strip();
    if (extra.length() > 120) throw ApiException.validation("note", "at most 120 characters");
    long before = book.openingBalance(accountId, start(d));
    long diff = balancePaise - before;
    if (diff == 0) return new OpeningResult(d, before, before, null);
    String text = "opening of " + DAY.format(d) + " set to Rs " + rupees(balancePaise) + (extra.isEmpty() ? "" : " - " + extra);
    var e = accounts.addEntry(actor, accountId, diff > 0 ? "IN" : "OUT", Math.abs(diff), start(d).minusSeconds(1), text, "BALANCE_CORRECTION");
    return new OpeningResult(d, before, balancePaise, e);
  }

  /** The statement as a PDF or Excel report: a summary, then each day with movement, its lines and its closing. */
  public ReportDoc document(Statement s) {
    var b = ReportDoc.builder("Bank statement - " + s.accountName(), shop.get().shopName(), ReportExports.period(s.from(), s.to()));
    b.facts("", List.of(new ReportDoc.Fact("Opening balance", ReportDoc.money(s.openingPaise())),
        new ReportDoc.Fact("Money in (credit)", ReportDoc.money(s.creditPaise())), new ReportDoc.Fact("Money out (debit)", ReportDoc.money(s.debitPaise())),
        new ReportDoc.Fact("Closing balance", ReportDoc.money(s.closingPaise()))));
    List<List<Object>> rows = new ArrayList<>();
    for (Day d : s.days()) {
      if (d.lines().isEmpty()) continue;
      rows.add(ReportDoc.row(DAY.format(d.date()), "Opening balance", null, null, ReportDoc.money(d.openingPaise())));
      for (Line l : d.lines()) {
        rows.add(ReportDoc.row(TIME.format(l.at()), l.particulars(), l.debitPaise() == 0 ? null : ReportDoc.money(l.debitPaise()),
            l.creditPaise() == 0 ? null : ReportDoc.money(l.creditPaise()), ReportDoc.money(l.balancePaise())));
      }
      rows.add(ReportDoc.row("", "Closing of " + DAY.format(d.date()), ReportDoc.money(d.debitPaise()), ReportDoc.money(d.creditPaise()),
          ReportDoc.money(d.closingPaise())));
    }
    b.table("Statement", List.of(ReportDoc.text("Date / time"), ReportDoc.text("Particulars"), ReportDoc.num("Debit (out)"),
            ReportDoc.num("Credit (in)"), ReportDoc.num("Balance")), rows,
        ReportDoc.row("Total", "", ReportDoc.money(s.debitPaise()), ReportDoc.money(s.creditPaise()), ReportDoc.money(s.closingPaise())));
    if (rows.isEmpty()) b.note("No money came in or went out in this period.");
    if (s.cut()) b.note("Only the first 20,000 lines are shown. Choose fewer days to see the rest.");
    return b.build();
  }

  /** The file name, without extension. */
  public static String baseName(Statement s) {
    return "BANK_STATEMENT_" + s.accountName() + "_" + s.from() + (s.from().equals(s.to()) ? "" : "_" + s.to());
  }

  private static String rupees(long paise) {
    long a = Math.abs(paise);
    return (paise < 0 ? "-" : "") + a / 100 + "." + String.format("%02d", a % 100);
  }
}
