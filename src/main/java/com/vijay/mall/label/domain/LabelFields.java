package com.vijay.mall.label.domain;

/**
 * Which fields a template prints and how.
 *
 * @param shopName print the shop name
 * @param productName which language(s) of the product name to print
 * @param packSize print the pack size ("500 g")
 * @param mrp print the maximum retail price
 * @param price print the selling price
 * @param packedOn print the packing date when the print request gives one
 * @param bestBefore print the best-before date when given
 * @param batchNo print the batch number when given
 * @param pricePerUnit print the price per kg, litre or piece when the pack size can be read
 * @param fontSize base font size in points (4 to 24); the price line is two points bigger
 * @param alignment alignment of the text lines
 * @param repackedBy print "Repacked By : shop, area" (null = yes: templates saved before this switch existed print it)
 * @param mobile print the shop's mobile number (null = yes)
 * @param fssai print the FSSAI licence number (null = yes)
 * @param foodMark print the product's veg / non-veg mark ("PURE VEG") (null = yes)
 * @param logo draw the shop logo on labels big enough for it, in PDF and picture printing (null = yes)
 */
public record LabelFields(boolean shopName, NameLanguage productName, boolean packSize, boolean mrp, boolean price, boolean packedOn,
                          boolean bestBefore, boolean batchNo, boolean pricePerUnit, int fontSize, Alignment alignment, Boolean repackedBy,
                          Boolean mobile, Boolean fssai, Boolean foodMark, Boolean logo) {
  /** Smallest base font size in points. */
  public static final int MIN_FONT = 4;
  /** Largest base font size in points. */
  public static final int MAX_FONT = 24;

  /** Which product name language is printed. */
  public enum NameLanguage { NONE, EN, GU, BOTH }

  /** Alignment of the text lines. */
  public enum Alignment { LEFT, CENTER, RIGHT }

  /** Fills in the defaults for values a request left out: no name and centred text. */
  public LabelFields {
    if (productName == null) productName = NameLanguage.NONE;
    if (alignment == null) alignment = Alignment.CENTER;
    if (repackedBy == null) repackedBy = true;
    if (mobile == null) mobile = true;
    if (fssai == null) fssai = true;
    if (foodMark == null) foodMark = true;
    if (logo == null) logo = true;
  }

  /** The fields of templates made before the shop details existed: those details are all printed. */
  public LabelFields(boolean shopName, NameLanguage productName, boolean packSize, boolean mrp, boolean price, boolean packedOn,
                     boolean bestBefore, boolean batchNo, boolean pricePerUnit, int fontSize, Alignment alignment) {
    this(shopName, productName, packSize, mrp, price, packedOn, bestBefore, batchNo, pricePerUnit, fontSize, alignment, true, true, true, true, true);
  }
}
