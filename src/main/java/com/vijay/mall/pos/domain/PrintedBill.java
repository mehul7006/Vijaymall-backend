package com.vijay.mall.pos.domain;

import com.vijay.mall.common.tax.GstRateJson;
import com.vijay.mall.pos.domain.PosRecords.SaleItemRecord;
import com.vijay.mall.pos.domain.PosRecords.SaleRecord;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Everything on the printed bill: the shop, the bill head, each item with MRP and selling price, what the customer saved and the
 * GST per rate. All money in paise.
 *
 * @param grossPaise what the goods cost at MRP
 * @param discountPaise coupon, coin and manual discounts together (already inside {@code savingsPaise})
 * @param savingsPaise gross less net: the lower selling prices and every discount
 * @param netPaise what the goods cost before rounding
 * @param chargesPaise additional charges (a counter bill has none)
 * @param payablePaise the amount to pay, after rounding
 */
public record PrintedBill(Shop shop, String billNo, String date, String time, String cashier, String customer, String city,
                          List<Line> lines, long grossPaise, long discountPaise, long savingsPaise, long netPaise, long chargesPaise,
                          long payablePaise, List<Tax> taxes, List<ReceiptData.PaymentLine> payments, long changePaise, int coinsEarned) {
  private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd-MM-yyyy", Locale.ENGLISH);
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("hh:mm:ss a", Locale.ENGLISH);

  /** The shop's part of the bill; {@code phone} is the help line at the bottom. Empty texts are not printed. */
  @Schema(name = "PrintedBillShop")
  public record Shop(String name, String address, String email, String phone, String gstin, String terms, String footer) {}

  /** One item: {@code qty} is pieces, or grams for a weighed item; MRP and selling price are for one piece or one kg. */
  @Schema(name = "PrintedBillLine")
  public record Line(String name, SoldBy soldBy, int qty, long mrpPaise, long pricePaise, long amountPaise) {}

  /** The GST of all items with one rate. */
  @Schema(name = "PrintedBillTax")
  public record Tax(@GstRateJson BigDecimal percent, long taxablePaise, long cgstPaise, long sgstPaise, long totalPaise) {}

  /**
   * Builds the bill of a sale.
   *
   * @param mrps MRP by product for the lines that were stored without one; a line without any MRP counts at its selling price
   */
  public static PrintedBill of(SaleRecord s, Shop shop, ZonedDateTime soldAt, String cashier, String customer, String city, Map<UUID, Long> mrps) {
    List<Line> lines = s.items().stream().map(i -> line(i, mrps)).toList();
    long gross = lines.stream().mapToLong(l -> l.soldBy().lineAmount(l.mrpPaise(), l.qty())).sum();
    long net = s.totalPaise() - s.roundOffPaise();
    return new PrintedBill(shop, s.invoiceNo(), DATE.format(soldAt), TIME.format(soldAt).toUpperCase(Locale.ENGLISH), cashier, customer, city, lines, gross,
        s.couponDiscountPaise() + s.coinDiscountPaise() + s.manualDiscountPaise(), gross - net, net, 0, s.totalPaise(), taxes(s.items()),
        s.payments().stream().map(p -> new ReceiptData.PaymentLine(p.mode(), p.amountPaise())).toList(), s.changePaise(), s.coinsEarned());
  }

  private static Line line(SaleItemRecord i, Map<UUID, Long> mrps) {
    Long mrp = i.mrpPaise() != null ? i.mrpPaise() : mrps.get(i.productId());
    return new Line(i.name(), i.soldBy(), i.qty(), mrp == null ? i.unitPricePaise() : Math.max(mrp, i.unitPricePaise()), i.unitPricePaise(), i.linePaise());
  }

  private static List<Tax> taxes(List<SaleItemRecord> items) {
    Map<BigDecimal, Tax> byRate = new TreeMap<>(); // a TreeMap compares 5 and 5.000 as the same rate
    for (SaleItemRecord i : items) {
      BigDecimal rate = i.gstPercent() == null ? BigDecimal.ZERO : i.gstPercent();
      byRate.merge(rate, new Tax(rate, i.taxablePaise(), i.cgstPaise(), i.sgstPaise(), i.taxablePaise() + i.cgstPaise() + i.sgstPaise()),
          (a, b) -> new Tax(a.percent(), a.taxablePaise() + b.taxablePaise(), a.cgstPaise() + b.cgstPaise(), a.sgstPaise() + b.sgstPaise(),
              a.totalPaise() + b.totalPaise()));
    }
    return List.copyOf(byRate.values());
  }
}
