package com.vijay.mall.report.app;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.pos.domain.InvoiceNumbers;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Sales register: every bill of a date range (counter bills and app orders) with its sale value, GST, discount, purchase cost,
 * payments, profit and profit %, each bill item by item, and the same sales product by product.
 *
 * <p>Rules, the same everywhere in this report:
 * <ul>
 *   <li>Counter bills count on the day they were billed; app orders on the day they were placed, unless cancelled or never paid.</li>
 *   <li>Returns reduce the bill they were made against (whatever day they happened): its amount, GST and cost.</li>
 *   <li>Sale value is the amount without GST ({@code bill amount - GST}); profit = sale value - purchase cost (FIFO cost of the lots
 *       the goods came from); profit % is profit out of the sale value.</li>
 *   <li>Purchase cost is unknown for goods sold before costs were recorded or taken from stock entered without a cost; such a bill or product shows its known cost with
 *       {@code costComplete=false} and no profit, and the totals count profit only over bills whose cost is complete.</li>
 * </ul>
 */
@Service
public class SalesRegisterService {
  /** Most days one report may cover. */
  public static final int MAX_DAYS = 366;
  /** Counter bills. */
  public static final String POS = "POS";
  /** App orders. */
  public static final String ONLINE = "ONLINE";

  /** An amount received in one way (CASH, UPI, CARD, CREDIT for counter bills; COD or ONLINE for app orders). */
  @Schema(name = "SalesPayAmount")
  public record PayAmount(String mode, long amountPaise) {}

  /**
   * One bill.
   * @param billPaise what the bill comes to after returns (GST included)
   * @param returnedPaise refunded on returns against this bill
   * @param salePaise {@code billPaise - gstPaise}
   * @param costPaise purchase cost of what stayed sold (the known part when {@code costComplete} is false)
   * @param profitPaise {@code salePaise - costPaise}; null when the cost is not complete
   * @param profitPercent profit out of the sale value, one decimal; null without a profit or sale
   * @param payments what was received, by mode
   */
  @Schema(name = "SalesRegisterBill")
  public record Bill(String source, UUID id, String billNo, Instant at, String customer, String status, int items, long billPaise,
                     long returnedPaise, long discountPaise, long gstPaise, long salePaise, long costPaise, boolean costComplete,
                     boolean gstKnown, Long profitPaise, Double profitPercent, List<PayAmount> payments) {}

  /** Totals of a report. Profit and profit % are over the bills whose cost is complete ({@code billsCostUnknown} are left out). */
  @Schema(name = "SalesRegisterTotals")
  public record Totals(int bills, int items, long billPaise, long returnedPaise, long discountPaise, long gstPaise, long salePaise, long costPaise,
                       long profitPaise, Double profitPercent, int billsCostUnknown, List<PayAmount> byMode) {}

  /** Bills of a range, newest first, a page at a time, with totals of the whole range. */
  @Schema(name = "SalesRegister")
  public record Register(LocalDate from, LocalDate to, String source, Totals totals, List<Bill> bills, int page, int size, boolean hasMore) {}

  /**
   * One item of a bill after returns. {@code qty} is pieces, or grams / ml when {@code weighed}.
   * @param ratePaise price of one piece (or of 1 kg / l when weighed)
   */
  @Schema(name = "SalesRegisterLine")
  public record Line(UUID productId, String name, String category, long qty, int returnedQty, boolean weighed, long ratePaise,
                     long discountPaise, long valuePaise, long gstPaise, long salePaise, Long costPaise, Long profitPaise, Double profitPercent) {}

  /** A bill with its items. */
  @Schema(name = "SalesRegisterBillDetail")
  public record BillDetail(Bill bill, List<Line> lines) {}

  /** One product over a range. */
  @Schema(name = "SalesItemRow")
  public record ItemRow(UUID productId, String name, String category, long qty, boolean weighed, int bills, long discountPaise,
                        long valuePaise, long gstPaise, long salePaise, long costPaise, boolean costComplete, Long profitPaise,
                        Double profitPercent) {}

  /** Products sold in a range, grouped by category (A to Z), best-selling first within a category. */
  @Schema(name = "SalesItemReport")
  public record ItemReport(LocalDate from, LocalDate to, String source, long valuePaise, long salePaise, long costPaise, long profitPaise,
                           Double profitPercent, int productsCostUnknown, List<ItemRow> items) {}

  /** One bill a product was sold on. */
  @Schema(name = "SalesItemBill")
  public record ItemBill(String source, UUID billId, String billNo, Instant at, long qty, boolean weighed, long valuePaise, long salePaise,
                         Long costPaise, Long profitPaise, Double profitPercent) {}

  /** The bills a product was sold on in a range. */
  @Schema(name = "SalesItemBills")
  public record ItemBills(UUID productId, String name, LocalDate from, LocalDate to, List<ItemBill> bills) {}

  /** A bill header as read. */
  private record Head(String source, UUID id, String billNo, Instant at, String customer, String status, long totalPaise, long returnedPaise,
                      long discountPaise, long headGstPaise) {}

  /** A line as read, already after returns. {@code costPaise} null = unknown; {@code gstPaise} null = not recorded. */
  private record Raw(String source, UUID billId, UUID productId, String name, String category, long qty, int returnedQty, boolean weighed,
                     long ratePaise, long discountPaise, long valuePaise, Long gstPaise, Long costPaise) {}

  private final JdbcClient jdbc;
  private final Clock clock;

  /** Creates the service. */
  public SalesRegisterService(JdbcClient jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  // ---------- public ----------
  /** The register of a range: bills newest first, {@code size} at a time, with totals of the whole range. */
  public Register register(LocalDate from, LocalDate to, String source, int page, int size) {
    LocalDate[] r = range(from, to);
    String src = source(source);
    List<Bill> all = bills(r[0], r[1], src, null);
    all.sort(Comparator.comparing(Bill::at).reversed().thenComparing(Bill::billNo));
    int s = Math.max(1, Math.min(size, 500));
    int p = Math.max(0, page);
    int start = Math.min(all.size(), p * s), end = Math.min(all.size(), start + s);
    return new Register(r[0], r[1], src, totals(all), all.subList(start, end), p, s, end < all.size());
  }

  /** The whole register of a range in one go (for the PDF / Excel download): every bill, newest first, with the totals. */
  public Register registerAll(LocalDate from, LocalDate to, String source) {
    LocalDate[] r = range(from, to);
    String src = source(source);
    List<Bill> all = bills(r[0], r[1], src, null);
    all.sort(Comparator.comparing(Bill::at).reversed().thenComparing(Bill::billNo));
    return new Register(r[0], r[1], src, totals(all), all, 0, all.size(), false);
  }

  /** One bill with its items. */
  public BillDetail bill(String source, UUID id) {
    String src = source(source);
    if (ALL.equals(src)) throw ApiException.validation("source", "must be POS or ONLINE");
    List<Head> heads = POS.equals(src) ? posHeads(null, null, id) : onlineHeads(null, null, id);
    if (heads.isEmpty()) throw ApiException.notFound("Bill");
    List<Raw> raws = POS.equals(src) ? posLines(null, null, id) : onlineLines(null, null, id);
    Bill b = bill(heads.getFirst(), raws, payments(src, List.of(id)).getOrDefault(id, List.of()));
    List<Line> lines = raws.stream().map(x -> {
      long gst = x.gstPaise() == null ? 0 : x.gstPaise();
      long sale = x.valuePaise() - gst;
      Long profit = x.costPaise() == null ? null : sale - x.costPaise();
      return new Line(x.productId(), x.name(), x.category(), x.qty(), x.returnedQty(), x.weighed(), x.ratePaise(), x.discountPaise(),
          x.valuePaise(), gst, sale, x.costPaise(), profit, percent(profit, sale));
    }).toList();
    return new BillDetail(b, lines);
  }

  /** Every product sold in the range with totals. */
  public ItemReport items(LocalDate from, LocalDate to, String source) {
    LocalDate[] r = range(from, to);
    String src = source(source);
    List<Raw> raws = lines(r[0], r[1], src, null);
    Map<UUID, List<Raw>> byProduct = new LinkedHashMap<>();
    raws.forEach(x -> byProduct.computeIfAbsent(x.productId(), k -> new ArrayList<>()).add(x));
    List<ItemRow> rows = new ArrayList<>();
    long value = 0, sale = 0, cost = 0, profit = 0, saleKnown = 0;
    int unknown = 0;
    for (var e : byProduct.entrySet()) {
      List<Raw> ls = e.getValue();
      Raw first = ls.getFirst();
      long q = 0, d = 0, v = 0, g = 0, c = 0;
      boolean complete = true;
      java.util.Set<UUID> billIds = new java.util.HashSet<>();
      for (Raw x : ls) {
        q += x.qty();
        d += x.discountPaise();
        v += x.valuePaise();
        g += x.gstPaise() == null ? 0 : x.gstPaise();
        if (x.costPaise() == null) complete = false;
        else c += x.costPaise();
        billIds.add(x.billId());
      }
      long s = v - g;
      Long p = complete ? s - c : null;
      rows.add(new ItemRow(e.getKey(), first.name(), first.category(), q, first.weighed(), billIds.size(), d, v, g, s, c, complete, p,
          percent(p, s)));
      value += v;
      sale += s;
      cost += c;
      if (complete) {
        profit += s - c;
        saleKnown += s;
      } else {
        unknown++;
      }
    }
    rows.sort(Comparator.comparing((ItemRow x) -> x.category().toLowerCase(Locale.ROOT)).thenComparing(ItemRow::valuePaise, Comparator.reverseOrder())
        .thenComparing(ItemRow::name));
    return new ItemReport(r[0], r[1], src, value, sale, cost, profit, percent(profit, saleKnown), unknown, rows);
  }

  /** The bills one product was sold on in the range, newest first. */
  public ItemBills itemBills(UUID productId, LocalDate from, LocalDate to, String source) {
    LocalDate[] r = range(from, to);
    String src = source(source);
    List<Raw> raws = lines(r[0], r[1], src, null).stream().filter(x -> x.productId().equals(productId)).toList();
    Map<UUID, Head> heads = new HashMap<>();
    if (!POS.equals(src)) onlineHeads(start(r[0]), end(r[1]), null).forEach(h -> heads.put(h.id(), h));
    if (!ONLINE.equals(src)) posHeads(start(r[0]), end(r[1]), null).forEach(h -> heads.put(h.id(), h));
    Map<UUID, List<Raw>> byBill = new LinkedHashMap<>();
    raws.forEach(x -> byBill.computeIfAbsent(x.billId(), k -> new ArrayList<>()).add(x));
    List<ItemBill> out = new ArrayList<>();
    for (var e : byBill.entrySet()) {
      Head h = heads.get(e.getKey());
      if (h == null) continue;
      long q = 0, v = 0, g = 0, c = 0;
      boolean complete = true;
      for (Raw x : e.getValue()) {
        q += x.qty();
        v += x.valuePaise();
        g += x.gstPaise() == null ? 0 : x.gstPaise();
        if (x.costPaise() == null) complete = false;
        else c += x.costPaise();
      }
      long s = v - g;
      Long p = complete ? s - c : null;
      out.add(new ItemBill(h.source(), h.id(), h.billNo(), h.at(), q, e.getValue().getFirst().weighed(), v, s, complete ? c : null, p,
          percent(p, s)));
    }
    out.sort(Comparator.comparing(ItemBill::at).reversed());
    String name = raws.isEmpty() ? "" : raws.getFirst().name();
    return new ItemBills(productId, name, r[0], r[1], out);
  }

  // ---------- building ----------
  private static final String ALL = "ALL";

  private List<Bill> bills(LocalDate from, LocalDate to, String src, UUID id) {
    Instant f = start(from), t = end(to);
    List<Bill> out = new ArrayList<>();
    for (String s : List.of(POS, ONLINE)) {
      if (!ALL.equals(src) && !s.equals(src)) continue;
      List<Head> heads = POS.equals(s) ? posHeads(f, t, id) : onlineHeads(f, t, id);
      if (heads.isEmpty()) continue;
      Map<UUID, List<Raw>> lines = new HashMap<>();
      (POS.equals(s) ? posLines(f, t, id) : onlineLines(f, t, id)).forEach(x -> lines.computeIfAbsent(x.billId(), k -> new ArrayList<>()).add(x));
      Map<UUID, List<PayAmount>> pays = payments(s, heads.stream().map(Head::id).toList());
      for (Head h : heads) out.add(bill(h, lines.getOrDefault(h.id(), List.of()), pays.getOrDefault(h.id(), List.of())));
    }
    return out;
  }

  private List<Raw> lines(LocalDate from, LocalDate to, String src, UUID id) {
    Instant f = start(from), t = end(to);
    List<Raw> out = new ArrayList<>();
    if (!ONLINE.equals(src)) out.addAll(posLines(f, t, id));
    if (!POS.equals(src)) out.addAll(onlineLines(f, t, id));
    return out;
  }

  private static Bill bill(Head h, List<Raw> lines, List<PayAmount> pays) {
    long cost = 0;
    boolean complete = !lines.isEmpty();
    boolean gstKnown = true;
    long lineGst = 0;
    for (Raw x : lines) {
      if (x.costPaise() == null) complete = false;
      else cost += x.costPaise();
      if (x.gstPaise() == null) gstKnown = false;
      else lineGst += x.gstPaise();
    }
    long billAmt = h.totalPaise() - h.returnedPaise();
    // counter bills carry their GST on the bill; app orders add it up from their lines (unknown on old orders)
    long gst = POS.equals(h.source()) ? h.headGstPaise() : lineGst;
    long sale = billAmt - gst;
    Long profit = complete ? sale - cost : null;
    return new Bill(h.source(), h.id(), h.billNo(), h.at(), h.customer(), h.status(), lines.size(), billAmt, h.returnedPaise(), h.discountPaise(),
        gst, sale, cost, complete, gstKnown, profit, percent(profit, sale), pays);
  }

  private static Totals totals(List<Bill> bills) {
    long amt = 0, ret = 0, disc = 0, gst = 0, sale = 0, cost = 0, profit = 0, saleKnown = 0;
    int unknown = 0, items = 0;
    Map<String, Long> modes = new LinkedHashMap<>();
    for (Bill b : bills) {
      amt += b.billPaise();
      items += b.items();
      ret += b.returnedPaise();
      disc += b.discountPaise();
      gst += b.gstPaise();
      sale += b.salePaise();
      cost += b.costPaise();
      if (b.profitPaise() != null) {
        profit += b.profitPaise();
        saleKnown += b.salePaise();
      } else {
        unknown++;
      }
      b.payments().forEach(p -> modes.merge(p.mode(), p.amountPaise(), Long::sum));
    }
    List<PayAmount> byMode = modes.entrySet().stream().map(e -> new PayAmount(e.getKey(), e.getValue())).toList();
    return new Totals(bills.size(), items, amt, ret, disc, gst, sale, cost, profit, percent(profit, saleKnown), unknown, byMode);
  }

  /** Profit out of sale, one decimal; null without a profit or a sale. */
  static Double percent(Long profit, long sale) {
    if (profit == null || sale <= 0) return null;
    return Math.round(profit * 1000.0 / sale) / 10.0;
  }

  // ---------- reading ----------
  private static final String COUNTED = "o.status NOT IN ('CANCELLED','PAYMENT_PENDING')";

  private List<Head> posHeads(Instant f, Instant t, UUID id) {
    return jdbc.sql("""
        select s.id, s.invoice_no, s.created_at, coalesce(nullif(u.name, ''), s.customer_mobile, '') customer, s.total_paise,
               cast(coalesce(r.refund, 0) as bigint) refund, s.coupon_discount_paise + s.coin_discount_paise + s.manual_discount_paise discount,
               cast(s.cgst_paise + s.sgst_paise - coalesce(r.gst, 0) as bigint) gst
        from pos_sale s
        left join users u on u.id = s.customer_id
        left join lateral (select sum(x.refund_paise) refund, sum(x.cgst_paise + x.sgst_paise) gst from pos_return x where x.sale_id = s.id) r on true
        where (cast(:id as uuid) is null or s.id = :id)
          and (cast(:f as timestamptz) is null or s.created_at >= :f) and (cast(:t as timestamptz) is null or s.created_at < :t)
        """).param("id", id).param("f", ts(f)).param("t", ts(t))
        .query((rs, i) -> new Head(POS, rs.getObject("id", UUID.class), rs.getString("invoice_no"), instant(rs, "created_at"),
            rs.getString("customer"), "COMPLETED", rs.getLong("total_paise"), rs.getLong("refund"), rs.getLong("discount"), rs.getLong("gst")))
        .list();
  }

  private List<Head> onlineHeads(Instant f, Instant t, UUID id) {
    return jdbc.sql("""
        select o.id, o.order_no, o.placed_at, coalesce(nullif(u.name, ''), u.mobile, '') customer, o.status, o.total_paise,
               cast(coalesce(r.refund, 0) as bigint) refund, o.coupon_discount_paise + o.coin_discount_paise discount
        from orders o
        join users u on u.id = o.user_id
        left join lateral (select sum(x.refund_paise) refund from order_return x where x.order_id = o.id) r on true
        where\s""" + COUNTED + """
           and (cast(:id as uuid) is null or o.id = :id)
          and (cast(:f as timestamptz) is null or o.placed_at >= :f) and (cast(:t as timestamptz) is null or o.placed_at < :t)
        """).param("id", id).param("f", ts(f)).param("t", ts(t))
        .query((rs, i) -> new Head(ONLINE, rs.getObject("id", UUID.class), rs.getString("order_no"), instant(rs, "placed_at"),
            rs.getString("customer"), rs.getString("status"), rs.getLong("total_paise"), rs.getLong("refund"), rs.getLong("discount"), 0))
        .list();
  }

  private List<Raw> posLines(Instant f, Instant t, UUID id) {
    return jdbc.sql("""
        select s.id bill_id, i.product_id, i.name, coalesce(c.name_en, '') category, i.sold_by, i.qty, i.returned_qty, i.unit_price_paise,
               i.discount_paise, cast(i.net_paise - coalesce(r.refund, 0) as bigint) value, cast(i.cgst_paise + i.sgst_paise - coalesce(r.gst, 0) as bigint) gst,
               case when i.cost_paise is null or coalesce(a.unknown, false) then null else cast(i.cost_paise - coalesce(a.ret, 0) as bigint) end cost
        from pos_sale_item i
        join pos_sale s on s.id = i.sale_id
        left join product p on p.id = i.product_id
        left join category c on c.id = p.category_id
        left join lateral (select sum(x.refund_paise) refund, sum(x.cgst_paise + x.sgst_paise) gst from pos_return_item x
                           where x.sale_item_id = i.id) r on true
        left join lateral (select sum(a.returned_cost_paise) ret, bool_or(not l.cost_known) unknown from stock_allocation a
                           join stock_lot l on l.id = a.lot_id where a.ref_type = 'POS_SALE_ITEM' and a.ref_id = i.id) a on true
        where (cast(:id as uuid) is null or s.id = :id)
          and (cast(:f as timestamptz) is null or s.created_at >= :f) and (cast(:t as timestamptz) is null or s.created_at < :t)
        order by s.created_at, i.name
        """).param("id", id).param("f", ts(f)).param("t", ts(t))
        .query((rs, i) -> new Raw(POS, rs.getObject("bill_id", UUID.class), rs.getObject("product_id", UUID.class), rs.getString("name"),
            rs.getString("category"), rs.getLong("qty") - rs.getInt("returned_qty"), rs.getInt("returned_qty"), "WEIGHT".equals(rs.getString("sold_by")),
            rs.getLong("unit_price_paise"), rs.getLong("discount_paise"), rs.getLong("value"), rs.getLong("gst"), rs.getObject("cost", Long.class)))
        .list();
  }

  private List<Raw> onlineLines(Instant f, Instant t, UUID id) {
    return jdbc.sql("""
        select o.id bill_id, i.product_id, i.name_snapshot, coalesce(c.name_en, '') category, i.qty, i.returned_qty, i.unit_price_paise,
               i.line_total_paise, i.coupon_discount_paise, i.taxable_paise, i.cgst_paise, i.sgst_paise, cast(coalesce(r.refund, 0) as bigint) refund,
               case when i.cost_paise is null or coalesce(a.unknown, false) then null else cast(i.cost_paise - coalesce(a.ret, 0) as bigint) end cost
        from order_item i
        join orders o on o.id = i.order_id
        left join product p on p.id = i.product_id
        left join category c on c.id = p.category_id
        left join lateral (select sum(x.refund_paise) refund from order_return_item x where x.order_item_id = i.id) r on true
        left join lateral (select sum(a.returned_cost_paise) ret, bool_or(not l.cost_known) unknown from stock_allocation a
                           join stock_lot l on l.id = a.lot_id where a.ref_type = 'ORDER_ITEM' and a.ref_id = i.id) a on true
        where\s""" + COUNTED + """
           and (cast(:id as uuid) is null or o.id = :id)
          and (cast(:f as timestamptz) is null or o.placed_at >= :f) and (cast(:t as timestamptz) is null or o.placed_at < :t)
        order by o.placed_at, i.name_snapshot
        """).param("id", id).param("f", ts(f)).param("t", ts(t))
        .query((rs, n) -> {
          int qty = rs.getInt("qty"), returned = rs.getInt("returned_qty");
          Long taxable = rs.getObject("taxable_paise", Long.class);
          long lineTotal = rs.getLong("line_total_paise");
          // the line's own amount after its coupon and coin share (recorded with the GST split); older orders: less the coupon only
          long gross = taxable == null ? lineTotal - rs.getLong("coupon_discount_paise")
              : taxable + rs.getLong("cgst_paise") + rs.getLong("sgst_paise");
          Long gst = taxable == null ? null
              : qty == 0 ? 0L : (rs.getLong("cgst_paise") + rs.getLong("sgst_paise")) * (qty - returned) / qty;
          return new Raw(ONLINE, rs.getObject("bill_id", UUID.class), rs.getObject("product_id", UUID.class), rs.getString("name_snapshot"),
              rs.getString("category"), qty - returned, returned, false, rs.getLong("unit_price_paise"), lineTotal - gross,
              gross - rs.getLong("refund"), gst, rs.getObject("cost", Long.class));
        }).list();
  }

  private Map<UUID, List<PayAmount>> payments(String source, List<UUID> ids) {
    Map<UUID, List<PayAmount>> out = new HashMap<>();
    if (ids.isEmpty()) return out;
    if (POS.equals(source)) {
      jdbc.sql("select sale_id, mode, sum(amount_paise) amt from pos_payment where sale_id in (:ids) group by sale_id, mode order by mode")
          .param("ids", ids).query(rs -> {
            out.computeIfAbsent(rs.getObject("sale_id", UUID.class), k -> new ArrayList<>()).add(new PayAmount(rs.getString("mode"), rs.getLong("amt")));
          });
    } else {
      jdbc.sql("select id, payment_method, total_paise from orders where id in (:ids)").param("ids", ids).query(rs -> {
        long amt = rs.getLong("total_paise");
        if (amt > 0) out.computeIfAbsent(rs.getObject("id", UUID.class), k -> new ArrayList<>())
            .add(new PayAmount(rs.getString("payment_method"), amt));
      });
    }
    return out;
  }

  // ---------- helpers ----------
  private LocalDate[] range(LocalDate from, LocalDate to) {
    LocalDate today = LocalDate.now(clock.withZone(InvoiceNumbers.SHOP_ZONE));
    LocalDate f = from == null ? today : from;
    LocalDate t = to == null ? f : to;
    if (t.isBefore(f)) throw ApiException.validation("to", "must not be before from");
    if (ChronoUnit.DAYS.between(f, t) + 1 > MAX_DAYS) throw ApiException.validation("to", "at most " + MAX_DAYS + " days at a time");
    return new LocalDate[] {f, t};
  }

  private static String source(String s) {
    String v = s == null || s.isBlank() ? ALL : s.strip().toUpperCase(Locale.ROOT);
    if (!ALL.equals(v) && !POS.equals(v) && !ONLINE.equals(v)) throw ApiException.validation("source", "must be ALL, POS or ONLINE");
    return v;
  }

  private static Instant start(LocalDate d) { return d.atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant(); }

  private static Instant end(LocalDate d) { return d.plusDays(1).atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant(); }

  private static Timestamp ts(Instant i) { return i == null ? null : Timestamp.from(i); }

  private static Instant instant(ResultSet rs, String c) throws SQLException {
    Timestamp t = rs.getTimestamp(c);
    return t == null ? null : t.toInstant();
  }
}
