package com.vijay.mall.report.app;

import com.vijay.mall.common.error.ApiException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Expiry report: the stock still on the shelf whose expiry date falls in a range of days, grouped day by day. It reads the stock lots, so a
 * lot that has been sold (or written off, or returned to the supplier) leaves the list by itself: only {@code qty_remaining > 0} counts.
 * Each lot shows the purchase it came from (invoice date, supplier, invoice number) and its value at cost.
 */
@Service
public class ExpiryReportService {
  private static final ZoneId SHOP = ZoneId.of("Asia/Kolkata");
  /** Most lots in one answer. */
  public static final int MAX_LOTS = 3000;

  /** One lot with stock. */
  public record ExpiryLot(UUID lotId, UUID productId, String name, String packSize, String batchNo, int qty, long unitCostPaise, long valuePaise,
                    Long mrpPaise, Long pricePaise, LocalDate purchaseDate, String supplierName, String invoiceNo, String source, String weighedUnit) {}

  /** One expiry day. {@code daysLeft} is negative for a day already past. */
  public record ExpiryDay(LocalDate date, long daysLeft, int lots, long qty, long valuePaise, List<ExpiryLot> items) {}

  /** The answer. */
  public record ExpiryReport(LocalDate from, LocalDate to, LocalDate today, int lots, long qty, long valuePaise, boolean truncated, List<ExpiryDay> days) {}

  private final JdbcClient jdbc;
  private final Clock clock;

  /** Creates the service. */
  public ExpiryReportService(JdbcClient jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /**
   * Stock expiring from {@code from} to {@code to} (both included, shop dates). Defaults: today to 30 days on. 400 when {@code to} is before
   * {@code from} or the range is longer than 5 years.
   */
  @Transactional(readOnly = true)
  public ExpiryReport report(LocalDate from, LocalDate to) {
    LocalDate today = LocalDate.now(clock.withZone(SHOP));
    LocalDate f = from == null ? today : from;
    LocalDate t = to == null ? f.plusDays(30) : to;
    if (t.isBefore(f)) throw ApiException.validation("to", "must not be before the from date");
    if (ChronoUnit.DAYS.between(f, t) > 366 * 5) throw ApiException.validation("to", "at most 5 years after the from date");
    List<Object[]> rows = jdbc.sql("""
            select l.id, l.product_id, p.name_en, coalesce(p.pack_size, '') pack_size, l.batch_no, l.qty_remaining, l.unit_cost, l.mrp_paise,
              l.price_paise, l.expiry_date, coalesce(pu.invoice_date, (l.received_at at time zone 'Asia/Kolkata')::date) purchase_date,
              coalesce(pu.supplier_name, '') supplier_name, coalesce(pu.invoice_no, '') invoice_no, l.source,
              case when x.sold_by = 'WEIGHT' then p.unit end weighed_unit
            from stock_lot l
            join product p on p.id = l.product_id
            left join product_pos x on x.product_id = p.id
            left join purchase_item pi on pi.id = l.purchase_item_id
            left join purchase pu on pu.id = pi.purchase_id
            where l.qty_remaining > 0 and l.expiry_date is not null and l.expiry_date between :f and :t
            order by l.expiry_date, p.name_en, l.received_at, l.id
            limit :lim""")
        .param("f", f).param("t", t).param("lim", MAX_LOTS + 1)
        .query((r, n) -> {
          long unit = r.getBigDecimal("unit_cost").setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
          int qty = r.getInt("qty_remaining");
          long value = r.getBigDecimal("unit_cost").multiply(java.math.BigDecimal.valueOf(qty)).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
          ExpiryLot lot = new ExpiryLot(r.getObject("id", UUID.class), r.getObject("product_id", UUID.class), r.getString("name_en"), r.getString("pack_size"),
              r.getString("batch_no"), qty, unit, value, (Long) r.getObject("mrp_paise"), (Long) r.getObject("price_paise"),
              r.getObject("purchase_date", LocalDate.class), r.getString("supplier_name"), r.getString("invoice_no"), r.getString("source"), r.getString("weighed_unit"));
          return new Object[] {r.getObject("expiry_date", LocalDate.class), lot};
        }).list();
    boolean truncated = rows.size() > MAX_LOTS;
    if (truncated) rows = rows.subList(0, MAX_LOTS);
    Map<LocalDate, List<ExpiryLot>> byDay = new LinkedHashMap<>();
    for (Object[] row : rows) byDay.computeIfAbsent((LocalDate) row[0], k -> new ArrayList<>()).add((ExpiryLot) row[1]);
    List<ExpiryDay> days = new ArrayList<>();
    long qty = 0, value = 0;
    for (var e : byDay.entrySet()) {
      long q = e.getValue().stream().mapToLong(ExpiryLot::qty).sum();
      long v = e.getValue().stream().mapToLong(ExpiryLot::valuePaise).sum();
      days.add(new ExpiryDay(e.getKey(), ChronoUnit.DAYS.between(today, e.getKey()), e.getValue().size(), q, v, e.getValue()));
      qty += q;
      value += v;
    }
    return new ExpiryReport(f, t, today, rows.size(), qty, value, truncated, days);
  }
}
