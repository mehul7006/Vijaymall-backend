package com.vijay.mall.report.app;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.inventory.domain.RemovalReason;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Stock removed without a sale (damaged, expired, stolen, own use, other) in a range of days: what, from which batch, its cost, why and by whom. */
@Service
public class DestroyedStockService {
  private static final ZoneId SHOP = ZoneId.of("Asia/Kolkata");
  /** Most entries in one answer. */
  public static final int MAX_ROWS = 3000;

  /**
   * One entry. {@code by} is empty for the daily expiry job. {@code returnedQty} of the units later went back to the supplier with the debit note
   * {@code supplierNote}: their cost {@code returnedCostPaise} is no loss. {@code hasBill}: the batch came from a purchase bill.
   * Quantities of weighed products are in grams.
   */
  public record DestroyedRow(UUID id, Instant at, UUID productId, String name, String packSize, String batchNo, LocalDate expiryDate, int qty, long costPaise,
                    boolean costKnown, String reason, String comment, String by, int returnedQty, long returnedCostPaise, String supplierNote, boolean hasBill, String weighedUnit) {}

  /** The entries and cost of one reason. */
  public record DestroyedReasonSum(String reason, long entries, long costPaise) {}

  /** The answer; the totals are without what went back to the supplier and cover the whole period, also when the list was cut. */
  public record DestroyedReport(LocalDate from, LocalDate to, long entries, long costPaise, boolean truncated, List<DestroyedReasonSum> reasons, List<DestroyedRow> items) {}

  private final JdbcClient jdbc;
  private final Clock clock;

  /** Creates the service. */
  public DestroyedStockService(JdbcClient jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /**
   * Entries made from {@code from} to {@code to} (shop dates, both included; default the last 30 days), newest first.
   *
   * @param reason one of {@link RemovalReason}, or null or blank for all
   * @throws ApiException 400 when the range is upside down or longer than 5 years, or the reason is unknown
   */
  @Transactional(readOnly = true)
  public DestroyedReport report(LocalDate from, LocalDate to, String reason) {
    LocalDate t = to == null ? LocalDate.now(clock.withZone(SHOP)) : to;
    LocalDate f = from == null ? t.minusDays(29) : from;
    if (t.isBefore(f)) throw ApiException.validation("to", "must not be before the from date");
    if (ChronoUnit.DAYS.between(f, t) > 366 * 5) throw ApiException.validation("to", "at most 5 years after the from date");
    String why = reason == null || reason.isBlank() ? "" : RemovalReason.parse(reason).name();
    OffsetDateTime start = f.atStartOfDay(SHOP).toInstant().atOffset(ZoneOffset.UTC);
    OffsetDateTime end = t.plusDays(1).atStartOfDay(SHOP).toInstant().atOffset(ZoneOffset.UTC);
    List<DestroyedReasonSum> sums = jdbc.sql("""
            select reason, count(*) n, sum(cost_paise - returned_cost_paise) cost from stock_removal
            where created_at >= :f and created_at < :t and (:r = '' or reason = :r) group by reason order by cost desc, reason""")
        .param("f", start).param("t", end).param("r", why)
        .query((r, _) -> new DestroyedReasonSum(r.getString("reason"), r.getLong("n"), r.getLong("cost"))).list();
    List<DestroyedRow> rows = new ArrayList<>(jdbc.sql("""
            select s.id, s.created_at, s.product_id, p.name_en, coalesce(p.pack_size, '') pack_size, l.batch_no, l.expiry_date, s.qty, s.cost_paise,
              s.cost_known, s.reason, s.comment, s.returned_qty, s.returned_cost_paise, s.supplier_note, l.purchase_item_id is not null has_bill,
              case when x.sold_by = 'WEIGHT' then p.unit end weighed_unit, coalesce(nullif(u.name, ''), u.email, u.mobile, '') by_name
            from stock_removal s join product p on p.id = s.product_id left join product_pos x on x.product_id = p.id join stock_lot l on l.id = s.lot_id left join users u on u.id = s.actor_id
            where s.created_at >= :f and s.created_at < :t and (:r = '' or s.reason = :r)
            order by s.created_at desc, s.id limit :lim""")
        .param("f", start).param("t", end).param("r", why).param("lim", MAX_ROWS + 1)
        .query((r, _) -> new DestroyedRow(r.getObject("id", UUID.class), r.getObject("created_at", OffsetDateTime.class).toInstant(),
            r.getObject("product_id", UUID.class), r.getString("name_en"), r.getString("pack_size"), r.getString("batch_no"),
            r.getObject("expiry_date", LocalDate.class), r.getInt("qty"), r.getLong("cost_paise"), r.getBoolean("cost_known"), r.getString("reason"),
            r.getString("comment"), r.getString("by_name"), r.getInt("returned_qty"), r.getLong("returned_cost_paise"), r.getString("supplier_note"),
            r.getBoolean("has_bill"), r.getString("weighed_unit"))).list());
    boolean cut = rows.size() > MAX_ROWS;
    if (cut) rows.removeLast();
    return new DestroyedReport(f, t, sums.stream().mapToLong(DestroyedReasonSum::entries).sum(), sums.stream().mapToLong(DestroyedReasonSum::costPaise).sum(), cut, sums, rows);
  }
}
