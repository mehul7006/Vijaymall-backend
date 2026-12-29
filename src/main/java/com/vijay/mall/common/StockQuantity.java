package com.vijay.mall.common;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;

/** How a stock quantity reads: goods sold by weight are counted in grams (or ml) and shown as kg (or L), everything else as the plain number. */
public final class StockQuantity {
  private static final Set<String> LIQUID = Set.of("l", "ltr", "litre", "liter", "ml");

  private StockQuantity() {}

  /** {@code weighedUnit} is the product's unit when it is sold by weight, null when it is counted: 100000 is "100 kg", 750 is "750 g". */
  public static String text(long qty, String weighedUnit) {
    if (weighedUnit == null) return Long.toString(qty);
    boolean liquid = LIQUID.contains(weighedUnit.strip().toLowerCase(Locale.ROOT));
    if (Math.abs(qty) < 1000) return qty + (liquid ? " ml" : " g");
    return BigDecimal.valueOf(qty, 3).stripTrailingZeros().toPlainString() + (liquid ? " L" : " kg");
  }

  /** The same for a table cell: counted goods stay a number. */
  public static Object cell(long qty, String weighedUnit) { return weighedUnit == null ? (Object) qty : text(qty, weighedUnit); }

  /** A total over counted and weighed goods, which cannot be added up: "12 + 100 kg". */
  public static Object total(long pieces, long grams) {
    if (grams == 0) return pieces;
    return pieces == 0 ? text(grams, "kg") : pieces + " + " + text(grams, "kg");
  }
}
