package com.vijay.mall.report.app;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.tax.GstRateJson;
import com.vijay.mall.common.tax.GstRates;
import com.vijay.mall.common.xlsx.XlsxSheet;
import com.vijay.mall.common.xlsx.XlsxSheet.Style;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.identity.infra.SmtpEmailOtpSender;
import com.vijay.mall.pos.domain.InvoiceNumbers;
import com.vijay.mall.pos.app.ShopService;
import com.vijay.mall.purchasing.infra.PurchaseReportRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.MailException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * The monthly GST computation the shop sends its CA: purchases (inward) and sales (outward) by GST rate with taxable value, SGST, CGST,
 * IGST, cess and net amount, the two totals and the difference ("credited tax" = outward minus inward). Purchases count by invoice date
 * and less their debit notes; sales count counter bills and online orders by the day they were made, less returns made in the month.
 * Online orders from before GST was recorded per line are left out. Also an Excel file of it, and the monthly e-mail to the CA.
 */
@Service
public class GstComputationService {
  private static final Logger log = LoggerFactory.getLogger(GstComputationService.class);
  /** Excel's content type. */
  public static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

  /** One GST rate (or a total, with a null rate). Amounts are paise. */
  public record Row(@GstRateJson BigDecimal gstPercent, long taxablePaise, long sgstPaise, long cgstPaise, long igstPaise, long cessPaise) {
    /** Taxable value plus all the taxes. */
    public long netPaise() { return taxablePaise + sgstPaise + cgstPaise + igstPaise + cessPaise; }

    /** SGST + CGST + IGST + cess. */
    public long taxPaise() { return sgstPaise + cgstPaise + igstPaise + cessPaise; }

    Row plus(Row o) {
      return new Row(gstPercent, taxablePaise + o.taxablePaise, sgstPaise + o.sgstPaise, cgstPaise + o.cgstPaise, igstPaise + o.igstPaise,
          cessPaise + o.cessPaise);
    }

    Row minus(Row o) {
      return new Row(null, taxablePaise - o.taxablePaise, sgstPaise - o.sgstPaise, cgstPaise - o.cgstPaise, igstPaise - o.igstPaise,
          cessPaise - o.cessPaise);
    }
  }

  /** Purchases or sales: one row per rate and the total. */
  public record Side(List<Row> rows, Row total) {}

  /** The month's computation; {@code credited} is outward minus inward. */
  public record Computation(String month, String shopName, LocalDate from, LocalDate to, Side inward, Side outward, Row credited) {}

  private static final Row ZERO = new Row(null, 0, 0, 0, 0, 0);
  private static final String COUNTED = "o.status NOT IN ('CANCELLED','PAYMENT_PENDING')";

  private final JdbcClient jdbc;
  private final PurchaseReportRepository purchases;
  private final ShopService shop;
  private final RuntimeSettings settings;
  private final SmtpEmailOtpSender mail;
  private final Clock clock;

  /** Creates the service. */
  public GstComputationService(JdbcClient jdbc, PurchaseReportRepository purchases, ShopService shop, RuntimeSettings settings,
                               SmtpEmailOtpSender mail, Clock clock) {
    this.jdbc = jdbc;
    this.purchases = purchases;
    this.shop = shop;
    this.settings = settings;
    this.mail = mail;
    this.clock = clock;
  }

  /** Last month (shop time), the one usually sent. */
  public YearMonth lastMonth() { return YearMonth.now(clock.withZone(InvoiceNumbers.SHOP_ZONE)).minusMonths(1); }

  /** Reads "2026-11"; blank means last month. 400 for anything else or a month in the future. */
  public YearMonth month(String text) {
    if (text == null || text.isBlank()) return lastMonth();
    YearMonth m;
    try {
      m = YearMonth.parse(text.strip());
    } catch (RuntimeException e) {
      throw ApiException.validation("month", "a month like 2026-11");
    }
    if (m.isAfter(YearMonth.now(clock.withZone(InvoiceNumbers.SHOP_ZONE)))) throw ApiException.validation("month", "is in the future");
    return m;
  }

  /** The computation of one month. */
  public Computation compute(YearMonth month) {
    LocalDate from = month.atDay(1), to = month.atEndOfMonth();
    Instant fromAt = from.atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant();
    Instant toAt = to.plusDays(1).atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant();
    Map<BigDecimal, Row> in = new TreeMap<>();
    for (PurchaseReportRepository.GstRow r : purchases.inputGst(from, to, fromAt, toAt)) {
      add(in, new Row(r.gstPercent(), r.taxablePaise(), r.sgstPaise(), r.cgstPaise(), r.igstPaise(), r.cessPaise()));
    }
    Map<BigDecimal, Row> out = new TreeMap<>();
    jdbc.sql("""
        select gst_percent, sum(taxable) taxable, sum(cgst) cgst, sum(sgst) sgst from (
          select i.gst_percent, i.taxable_paise taxable, i.cgst_paise cgst, i.sgst_paise sgst
          from pos_sale_item i join pos_sale s on s.id = i.sale_id where s.created_at >= :f and s.created_at < :t
          union all
          select i.gst_percent, -ri.taxable_paise, -ri.cgst_paise, -ri.sgst_paise
          from pos_return_item ri join pos_return r on r.id = ri.return_id join pos_sale_item i on i.id = ri.sale_item_id
          where r.created_at >= :f and r.created_at < :t
          union all
          select i.gst_percent, i.taxable_paise, i.cgst_paise, i.sgst_paise
          from order_item i join orders o on o.id = i.order_id
          where\s""" + COUNTED + """
             and i.gst_percent is not null and o.placed_at >= :f and o.placed_at < :t
          union all
          select i.gst_percent, -(i.taxable_paise * ri.qty / i.qty), -(i.cgst_paise * ri.qty / i.qty), -(i.sgst_paise * ri.qty / i.qty)
          from order_return_item ri join order_return r on r.id = ri.return_id join order_item i on i.id = ri.order_item_id
            join orders o on o.id = i.order_id
          where\s""" + COUNTED + """
             and i.gst_percent is not null and i.qty > 0 and r.created_at >= :f and r.created_at < :t
        ) x group by gst_percent""")
        .param("f", java.sql.Timestamp.from(fromAt)).param("t", java.sql.Timestamp.from(toAt))
        .query(rs -> {
          add(out, new Row(GstRates.normalize(rs.getBigDecimal("gst_percent")), rs.getLong("taxable"), rs.getLong("sgst"), rs.getLong("cgst"), 0, 0));
        });
    Side inward = side(in), outward = side(out);
    String name = month.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + month.getYear();
    return new Computation(name, shop.get().shopName(), from, to, inward, outward, outward.total().minus(inward.total()));
  }

  private static void add(Map<BigDecimal, Row> m, Row r) {
    BigDecimal key = r.gstPercent() == null ? BigDecimal.ZERO : r.gstPercent().stripTrailingZeros();
    m.merge(key, new Row(key, r.taxablePaise(), r.sgstPaise(), r.cgstPaise(), r.igstPaise(), r.cessPaise()), Row::plus);
  }

  private static Side side(Map<BigDecimal, Row> m) {
    List<Row> rows = new ArrayList<>();
    Row total = ZERO;
    for (Row r : m.values()) {
      if (r.taxablePaise() == 0 && r.taxPaise() == 0) continue;
      rows.add(r);
      total = total.plus(r);
    }
    return new Side(rows, new Row(null, total.taxablePaise(), total.sgstPaise(), total.cgstPaise(), total.igstPaise(), total.cessPaise()));
  }

  // ---------- Excel ----------
  private static final String[] HEAD = {"GST %", "Taxable", "SGST", "CGST", "IGST", "Cess", "Net Amount"};

  /** The file name, for example {@code GST_COMPUTATION_2026-11.xlsx}. */
  public static String fileName(YearMonth m) { return "GST_COMPUTATION_" + m + ".xlsx"; }

  /** The month's computation as an Excel sheet laid out like the usual "GST Computation Summary". */
  public byte[] excel(YearMonth month) { return excel(compute(month)); }

  static byte[] excel(Computation c) {
    XlsxSheet x = new XlsxSheet("GST Computation");
    int last = 14;
    x.set(0, 0, c.shopName().toUpperCase(Locale.ROOT), Style.TITLE).merge(0, 0, 0, last);
    x.set(1, 0, "GST Computation Summary", Style.HEADER).merge(1, 0, 1, last);
    x.set(2, 0, "Month : " + c.month() + "  (" + c.from() + " to " + c.to() + ")", Style.HEADER).merge(2, 0, 2, last);
    x.set(4, 0, "Inward Summary", Style.HEADER).merge(4, 0, 4, 6);
    x.set(4, 8, "Outward Summary", Style.HEADER).merge(4, 8, 4, 14);
    x.set(5, 0, "Purchase", Style.BOLD);
    x.set(5, 8, "Sales", Style.BOLD);
    for (int i = 0; i < HEAD.length; i++) {
      x.set(6, i, HEAD[i], Style.HEADER);
      x.set(6, 8 + i, HEAD[i], Style.HEADER);
    }
    int end = Math.max(table(x, 7, 0, c.inward()), table(x, 7, 8, c.outward()));
    int s = end + 2;
    String[] sum = {"Taxable Amount", "SGST Amount", "CGST Amount", "IGST Amount", "Cess Amount", "Net Amount"};
    x.set(s, 0, "Summary", Style.BOLD);
    for (int i = 0; i < sum.length; i++) x.set(s, 2 + i, sum[i], Style.HEADER);
    amounts(x, s + 1, "Inward Tax Details", c.inward().total(), c.inward().total().netPaise());
    amounts(x, s + 2, "Outward Tax Details", c.outward().total(), c.outward().total().netPaise());
    for (int i = 0; i < sum.length; i++) x.set(s + 4, 2 + i, i == sum.length - 1 ? "Total Tax Amount" : sum[i], Style.HEADER);
    amounts(x, s + 5, "Credited Tax (outward - inward)", c.credited(), c.credited().taxPaise());
    x.width(0, 12);
    for (int col = 1; col <= 14; col++) x.width(col, col == 7 ? 3 : 14);
    return x.toBytes();
  }

  private static int table(XlsxSheet x, int row, int col, Side side) {
    int r = row;
    for (Row v : side.rows()) {
      x.set(r, col, v.gstPercent().doubleValue(), Style.NUMBER);
      cells(x, r++, col + 1, v, Style.NUMBER);
    }
    x.set(r, col, "TOTAL :", Style.BOLD);
    cells(x, r, col + 1, side.total(), Style.BOLD_NUMBER);
    return r;
  }

  private static void cells(XlsxSheet x, int r, int col, Row v, Style st) {
    long[] a = {v.taxablePaise(), v.sgstPaise(), v.cgstPaise(), v.igstPaise(), v.cessPaise(), v.netPaise()};
    for (int i = 0; i < a.length; i++) x.set(r, col + i, a[i] / 100.0, st);
  }

  private static void amounts(XlsxSheet x, int r, String label, Row v, long last) {
    x.set(r, 0, label, Style.BOLD);
    long[] a = {v.taxablePaise(), v.sgstPaise(), v.cgstPaise(), v.igstPaise(), v.cessPaise(), last};
    for (int i = 0; i < a.length; i++) x.set(r, 2 + i, a[i] / 100.0, Style.NUMBER);
  }

  // ---------- e-mail to the CA ----------
  /** The CA's address from the settings, or blank. */
  public String caEmail() { return settings.get(Settings.GST_REPORT_CA_EMAIL).strip(); }

  /** Whether last month's computation is e-mailed on the 1st. */
  public boolean autoSend() { return settings.getBool(Settings.GST_REPORT_AUTO_SEND); }

  /**
   * E-mails the month's computation to the CA. 400 {@code CA_EMAIL_MISSING} without an address, 503 {@code GST_MAIL_FAILED} when the
   * mail server refuses or cannot be reached.
   */
  public String send(YearMonth month) {
    String to = caEmail();
    if (to.isEmpty() || !to.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "CA_EMAIL_MISSING", "Type the CA's e-mail address first", Map.of("field", "gstReport.caEmail"));
    }
    Computation c = compute(month);
    try {
      mail.sendFile(to, c.shopName() + " - GST computation " + c.month(),
          "Dear Sir/Madam,\n\nPlease find attached the GST computation of " + c.shopName() + " for " + c.month() + ".\n\n"
              + "Outward taxable: Rs " + rupees(c.outward().total().taxablePaise()) + ", tax: Rs " + rupees(c.outward().total().taxPaise()) + "\n"
              + "Inward taxable: Rs " + rupees(c.inward().total().taxablePaise()) + ", tax: Rs " + rupees(c.inward().total().taxPaise()) + "\n\n"
              + "Regards,\n" + c.shopName(),
          fileName(month), excel(c), XLSX);
    } catch (MailException e) {
      log.error("Could not e-mail the GST computation ({}): {}", e.getClass().getSimpleName(), e.getMessage());
      throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "GST_MAIL_FAILED",
          "The e-mail could not be sent. Check the e-mail (SMTP) settings and try again.");
    }
    log.info("GST computation {} e-mailed to the CA", month);
    return to;
  }

  private static String rupees(long paise) { return String.format(Locale.ROOT, "%,.2f", paise / 100.0); }

  /** On the 1st of every month at 07:00 shop time, when switched on: last month's computation to the CA. */
  @Scheduled(cron = "0 0 7 1 * *", zone = "Asia/Kolkata")
  public void monthly() {
    if (!settings.getBool(Settings.GST_REPORT_AUTO_SEND)) return;
    try {
      send(lastMonth());
    } catch (RuntimeException e) {
      log.error("Monthly GST computation was not sent: {}", e.getMessage());
    }
  }
}
