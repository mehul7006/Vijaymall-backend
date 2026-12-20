package com.vijay.mall.label.domain;

import com.vijay.mall.label.domain.LabelFields.Alignment;
import com.vijay.mall.label.domain.LabelFields.NameLanguage;
import com.vijay.mall.label.domain.LabelTemplate.BarcodeType;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Works out where everything goes on one label: text lines from the top, the barcode in the space that is left. Every output
 * format (PDF, printer languages, JSON) draws from these positions, so they all agree.
 */
public final class LabelLayout {
  /** Space kept free at every edge of a label, in millimetres. */
  public static final double PADDING_MM = 1.5;
  /** A point in millimetres. */
  static final double MM_PER_PT = 25.4 / 72;
  /** Line height as a multiple of the font size. */
  static final double LINE_FACTOR = 1.2;
  /** Smallest barcode box height for EAN-13 and Code 128 (bars plus digits). */
  static final double MIN_LINEAR_MM = 7;
  /** The same on a label that has no room for more. */
  static final double MIN_LINEAR_COMPACT_MM = 5;
  /** Largest barcode box height for EAN-13 and Code 128. */
  static final double MAX_LINEAR_MM = 16;
  /** Smallest QR code side. */
  static final double MIN_QR_MM = 10;
  /** Widest EAN-13 drawn (the nominal size is 37.3 mm). */
  static final double EAN_WIDTH_MM = 36;
  private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yy", Locale.ROOT);

  private LabelLayout() { }

  /**
   * The result of laying out a label.
   *
   * @param elements the things to draw
   * @param neededMm height the content needs (padding included)
   * @param availableMm height the label has
   */
  public record Layout(List<LabelElement> elements, double neededMm, double availableMm) {
    /** True when everything fits inside the label. */
    public boolean fits() { return neededMm <= availableMm + 1e-9; }
  }

  /** Formats paise as {@code Rs 59.00}; the rupee sign is not in printer fonts. */
  public static String money(long paise) { return String.format(Locale.ROOT, "Rs %d.%02d", paise / 100, paise % 100); }

  /** True when the text has a letter from the Gujarati block. */
  public static boolean hasGujarati(String text) { return text.chars().anyMatch(c -> c >= 0x0A80 && c <= 0x0AFF); }

  /**
   * Lays out one label of the template with the given data. A label too low for one field per line (34 x 20 mm, A4 sheets with 65 or
   * 84 stickers) is laid out tighter: the pack size follows the name, and MRP and price share a line.
   */
  public static Layout layout(LabelTemplate t, LabelData d) {
    if (t.widthMm() >= DETAILED_MIN_WIDTH_MM && t.heightMm() >= DETAILED_MIN_HEIGHT_MM) {
      Layout detailed = filled(t, d);
      if (detailed.fits()) return detailed;
    }
    Layout full = stacked(t, d, true);
    if (full.fits()) return full;
    Layout normal = stacked(t, d, false);
    if (normal.fits()) return normal;
    Layout tight = compact(t, d);
    return tight.fits() ? tight : normal;
  }

  /** Smallest label that gets the two-column layout with the shop details (the 100 x 50 mm roll and the like). */
  static final double DETAILED_MIN_WIDTH_MM = 70;
  /** The same, height. */
  static final double DETAILED_MIN_HEIGHT_MM = 38;
  private static final DateTimeFormatter FULL_DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ROOT);

  /**
   * A large label laid out like a packed-goods sticker: the name and pack size across the top; packing date, best before, MRP and batch
   * on the left with the veg mark and the barcode on the right; then "Repacked By", mobile and FSSAI lines; at the bottom the logo
   * beside the MRP and the selling price, both bigger than everything else so the customer sees the saving at a glance.
   */
  /** Smallest and largest factor the detailed layout scales its letters by to fill the label. */
  static final double MIN_SCALE = 0.8, MAX_SCALE = 3;
  /** Tallest barcode on a detailed label. */
  static final double MAX_DETAILED_CODE_MM = 22;
  /** Extra space left free on the right edge of a large (detailed) label, on top of the 2 mm margin. */
  static final double RIGHT_SAFETY_MM = 2;

  /**
   * The detailed layout with the letters as big as the label allows: the largest scale at which everything still fits, then the
   * height left over shared out between the blocks, so the sticker is used from top to bottom whatever its size.
   */
  static Layout filled(LabelTemplate t, LabelData d) {
    Layout small = detailed(t, d, MIN_SCALE, 0);
    if (!small.fits()) return small;
    double lo = MIN_SCALE, hi = MAX_SCALE;
    if (detailed(t, d, hi, 0).fits()) lo = hi;
    for (int i = 0; i < 20 && hi - lo > 0.005; i++) {
      double mid = (lo + hi) / 2;
      if (detailed(t, d, mid, 0).fits()) lo = mid; else hi = mid;
    }
    Layout best = detailed(t, d, lo, 0);
    double gaps = detailed(t, d, lo, 1).neededMm() - best.neededMm();
    double slack = best.availableMm() - best.neededMm();
    if (gaps < 0.5 || slack <= 0) return best;
    Layout spread = detailed(t, d, lo, slack / gaps);
    return spread.fits() ? spread : best;
  }

  private static Layout detailed(LabelTemplate t, LabelData d, double scale, double gap) {
    LabelFields f = t.fields();
    double pad = 2;
    // 2 mm more is kept free on the right: thermal printers often sit the roll a little to one side, and the last letters there were cut
    double usableW = t.widthMm() - 2 * pad - RIGHT_SAFETY_MM;
    double body = Math.max(6, Math.min(f.fontSize(), 8.5 * t.heightMm() / 50)) * scale;
    List<LabelElement> out = new ArrayList<>();
    double y = pad;
    boolean repacked = f.repackedBy() && notBlank(d.repackedBy());
    if (f.shopName() && notBlank(d.shopName()) && !repacked) y = sized(out, pad, y, usableW, d.shopName(), body, true, Alignment.CENTER);
    NameLanguage lang = f.productName();
    String pack = f.packSize() && notBlank(d.packSize()) ? d.packSize().strip() : "";
    boolean english = lang == NameLanguage.EN || lang == NameLanguage.BOTH || (lang == NameLanguage.GU && blank(d.nameGu()));
    if (english) {
      y = sized(out, pad, y, usableW, withPack(d.nameEn(), pack, body + 2, usableW, false).toUpperCase(Locale.ROOT), body + 2, true, Alignment.CENTER);
      pack = "";
    }
    if ((lang == NameLanguage.GU || lang == NameLanguage.BOTH) && notBlank(d.nameGu())) {
      y = sized(out, pad, y, usableW, withPack(d.nameGu(), pack, body + 1, usableW, true), body + 1, false, Alignment.CENTER);
      pack = "";
    }
    if (!pack.isEmpty()) y = sized(out, pad, y, usableW, pack, body, false, Alignment.CENTER);
    y += 0.6 + gap;

    // left: the details, label and value in two columns; right: veg mark and barcode
    double leftW = usableW * 0.54, rightX = pad + leftW + 1, rightW = usableW - leftW - 1;
    List<String[]> rows = new ArrayList<>();
    if (f.packedOn() && d.packedOn() != null) rows.add(new String[] {"PKD", FULL_DATE.format(d.packedOn())});
    if (f.bestBefore() && d.bestBefore() != null) rows.add(new String[] {"BEST BEFORE", FULL_DATE.format(d.bestBefore())});
    if (f.batchNo() && notBlank(d.batchNo())) rows.add(new String[] {"BATCH", d.batchNo().strip()});
    if (f.pricePerUnit() && notBlank(d.pricePerUnit())) rows.add(new String[] {"RATE", d.pricePerUnit()});
    double labelW = Math.min(leftW * 0.48, "BEST BEFORE ".length() * body * MM_PER_PT * 0.6);
    double top = y, left = y;
    for (String[] r : rows) {
      sized(out, pad, left, labelW, r[0], body, false, Alignment.LEFT);
      left = sized(out, pad + labelW, left, leftW - labelW, ": " + r[1], body, false, Alignment.LEFT);
    }
    double right = top;
    if (f.foodMark() && notBlank(d.foodMark())) {
      right = sized(out, rightX, right, rightW, "VEG".equals(d.foodMark()) ? "PURE VEG" : "NON VEG", body - 1, true, Alignment.RIGHT);
    }
    boolean qr = t.barcodeType() == BarcodeType.QR;
    double codeH = Math.max(qr ? MIN_QR_MM : MIN_LINEAR_MM, Math.min(MAX_DETAILED_CODE_MM, Math.max(left - right, 11 * scale)));
    // with nothing on the left the barcode is centred across the label instead of leaving the left half empty
    boolean alone = rows.isEmpty() && right == top;
    double codeX = alone ? pad : rightX, codeBox = alone ? usableW : rightW;
    double codeW = qr ? codeH : t.barcodeType() == BarcodeType.EAN13 ? Math.min(codeBox, EAN_WIDTH_MM) : alone ? Math.min(codeBox, usableW * 0.6) : codeBox;
    if (qr && codeW > codeBox) codeW = codeH = codeBox;
    out.add(new LabelElement.Barcode(codeX + (codeBox - codeW) / 2, right, codeW, codeH, t.barcodeType(), d.barcodePayload(), !qr));
    y = Math.max(left, right + codeH) + 0.8 + gap;

    // the shop: who packed it, mobile, licence
    if (repacked) y = sized(out, pad, y, usableW, "Repacked By : " + d.repackedBy().strip(), body, true, Alignment.CENTER);
    if (f.mobile() && notBlank(d.mobile())) y = sized(out, pad, y, usableW, "Mo.no : " + d.mobile().strip(), body, false, Alignment.CENTER);
    if (f.fssai() && notBlank(d.fssai())) y = sized(out, pad, y, usableW, "Fssai Lic no. " + d.fssai().strip(), body - 0.5, false, Alignment.CENTER);

    // the logo, then MRP and selling price in big letters (the price the biggest)
    boolean logo = f.logo() && d.logo() != null;
    double logoW = logo ? usableW * 0.26 : 0;
    double textX = pad + logoW, textW = usableW - logoW;
    y += gap;
    double block = y;
    if (f.mrp() && d.mrpPaise() > 0) block = gap + sized(out, textX, block, textW, "MRP : " + money(d.mrpPaise()) + " /-", body * 1.5, true, Alignment.CENTER);
    if (f.price()) block = sized(out, textX, block, textW, money(d.pricePaise()) + " / only", body * 1.9, true, Alignment.CENTER);
    double priceRow = block - y;
    if (logo) {
      double h = Math.max(priceRow, Math.min(10, t.heightMm() - pad - y));
      out.add(new LabelElement.Logo(pad, y, logoW, h, d.logo()));
      priceRow = Math.max(priceRow, h);
    }
    return new Layout(out, y + priceRow + pad, t.heightMm());
  }

  private static Layout compact(LabelTemplate t, LabelData d) {
    LabelFields f = t.fields();
    double pad = t.heightMm() < 15 ? 0.5 : 1;
    double usableW = t.widthMm() - 2 * pad;
    double base = f.fontSize();
    List<LabelElement> out = new ArrayList<>();
    double y = pad;
    if (f.shopName() && notBlank(d.shopName())) y = line(out, pad, y, usableW, d.shopName(), base, true, f.alignment());
    String pack = packLine(f, d);
    NameLanguage lang = f.productName();
    boolean english = lang == NameLanguage.EN || lang == NameLanguage.BOTH || (lang == NameLanguage.GU && blank(d.nameGu()));
    boolean gujarati = (lang == NameLanguage.GU || lang == NameLanguage.BOTH) && notBlank(d.nameGu());
    if (english) {
      y = line(out, pad, y, usableW, withPack(d.nameEn(), pack, base, usableW, false), base, true, f.alignment());
      pack = "";
    }
    if (gujarati) {
      y = line(out, pad, y, usableW, withPack(d.nameGu(), pack, base, usableW, true), base, false, f.alignment());
      pack = "";
    }
    if (!pack.isEmpty()) y = line(out, pad, y, usableW, pack, base, false, f.alignment());
    if (f.mrp() && f.price()) {
      double left = usableW * 0.52;
      line(out, pad, y, left, "MRP " + money(d.mrpPaise()).substring(3), base, false, Alignment.LEFT);
      y = line(out, pad + left, y, usableW - left, money(d.pricePaise()), base, true, Alignment.RIGHT);
    } else if (f.mrp()) {
      y = line(out, pad, y, usableW, "MRP " + money(d.mrpPaise()), base, true, f.alignment());
    } else if (f.price()) {
      y = line(out, pad, y, usableW, money(d.pricePaise()), base, true, f.alignment());
    }
    String dates = dateLine(f, d);
    if (!dates.isEmpty()) y = line(out, pad, y, usableW, dates, base, false, f.alignment());
    if (f.batchNo() && notBlank(d.batchNo())) y = line(out, pad, y, usableW, "Batch " + d.batchNo().strip(), base, false, f.alignment());
    if (!out.isEmpty()) y += 0.3;
    return withBarcode(t, d, out, y, pad, usableW, MIN_LINEAR_COMPACT_MM);
  }

  /** The name followed by the pack size; a name too long for the line is cut so that the pack size stays readable. */
  private static String withPack(String name, String pack, double pt, double widthMm, boolean gujarati) {
    if (pack.isEmpty() || name.toLowerCase(Locale.ROOT).contains(pack.toLowerCase(Locale.ROOT))) return name;
    double packMm = (pack.length() + 1) * pt * MM_PER_PT * (gujarati ? 0.65 : 0.55);
    return fit(name, pt, Math.max(0, widthMm - packMm), gujarati) + " " + pack;
  }

  private static Layout stacked(LabelTemplate t, LabelData d, boolean shopLines) {
    LabelFields f = t.fields();
    double pad = PADDING_MM;
    double usableW = t.widthMm() - 2 * pad;
    double base = f.fontSize();
    List<LabelElement> out = new ArrayList<>();
    double y = pad;
    if (f.shopName() && notBlank(d.shopName())) y = line(out, y, usableW, d.shopName(), base, true, f.alignment());
    NameLanguage lang = f.productName();
    if (lang == NameLanguage.EN || lang == NameLanguage.BOTH || (lang == NameLanguage.GU && blank(d.nameGu()))) {
      y = line(out, y, usableW, d.nameEn(), base, true, f.alignment());
    }
    if ((lang == NameLanguage.GU || lang == NameLanguage.BOTH) && notBlank(d.nameGu())) {
      y = line(out, y, usableW, d.nameGu(), base, false, f.alignment());
    }
    String pack = packLine(f, d);
    if (!pack.isEmpty()) y = line(out, y, usableW, pack, base, false, f.alignment());
    if (f.mrp()) y = line(out, y, usableW, "MRP " + money(d.mrpPaise()), base, false, f.alignment());
    if (f.price()) y = line(out, y, usableW, money(d.pricePaise()), base + 2, true, f.alignment());
    String dates = dateLine(f, d);
    if (!dates.isEmpty()) y = line(out, y, usableW, dates, base, false, f.alignment());
    if (f.batchNo() && notBlank(d.batchNo())) y = line(out, y, usableW, "Batch " + d.batchNo().strip(), base, false, f.alignment());
    if (shopLines) {
      if (f.foodMark() && notBlank(d.foodMark())) {
        y = line(out, y, usableW, "VEG".equals(d.foodMark()) ? "PURE VEG" : "NON VEG", base, true, f.alignment());
      }
      if (f.repackedBy() && notBlank(d.repackedBy())) y = line(out, y, usableW, "Repacked By : " + d.repackedBy().strip(), base, false, f.alignment());
      if (f.mobile() && notBlank(d.mobile())) y = line(out, y, usableW, "Mo.no : " + d.mobile().strip(), base, false, f.alignment());
      if (f.fssai() && notBlank(d.fssai())) y = line(out, y, usableW, "Fssai Lic no. " + d.fssai().strip(), base, false, f.alignment());
    }
    if (!out.isEmpty()) y += 0.5;
    return withBarcode(t, d, out, y, pad, usableW, MIN_LINEAR_MM);
  }

  /** Adds the barcode in what is left under the text. */
  private static Layout withBarcode(LabelTemplate t, LabelData d, List<LabelElement> out, double y, double pad, double usableW, double minLinear) {
    double room = t.heightMm() - pad - y;
    boolean qr = t.barcodeType() == BarcodeType.QR;
    double minimum = qr ? MIN_QR_MM : minLinear;
    double height = qr ? Math.min(Math.min(room, usableW), 24) : Math.min(room, MAX_LINEAR_MM);
    double width = qr ? height : t.barcodeType() == BarcodeType.EAN13 ? Math.min(usableW, EAN_WIDTH_MM) : usableW;
    if (room >= minimum) {
      out.add(new LabelElement.Barcode(pad + (usableW - width) / 2, y, width, height, t.barcodeType(), d.barcodePayload(), !qr));
    }
    return new Layout(out, y + minimum + pad, t.heightMm());
  }

  private static String packLine(LabelFields f, LabelData d) {
    String pack = f.packSize() && notBlank(d.packSize()) ? d.packSize().strip() : "";
    String per = f.pricePerUnit() && notBlank(d.pricePerUnit()) ? d.pricePerUnit() : "";
    if (!pack.isEmpty() && !per.isEmpty()) return pack + "  " + per;
    return pack.isEmpty() ? per : pack;
  }

  private static String dateLine(LabelFields f, LabelData d) {
    String packed = f.packedOn() && d.packedOn() != null ? "Pkd " + date(d.packedOn()) : "";
    String best = f.bestBefore() && d.bestBefore() != null ? "BB " + date(d.bestBefore()) : "";
    return packed.isEmpty() ? best : best.isEmpty() ? packed : packed + "  " + best;
  }

  private static String date(LocalDate date) { return DATE.format(date); }

  private static double line(List<LabelElement> out, double y, double usableW, String text, double pt, boolean bold, Alignment align) {
    return line(out, PADDING_MM, y, usableW, text, pt, bold, align);
  }

  private static double line(List<LabelElement> out, double x, double y, double usableW, String text, double pt, boolean bold, Alignment align) {
    double h = pt * MM_PER_PT * LINE_FACTOR;
    boolean gu = hasGujarati(text);
    out.add(new LabelElement.Text(x, y, usableW, h, fit(text, pt, usableW, gu), pt, bold, align, gu));
    return y + h;
  }

  /**
   * A line whose letters are made smaller (down to 60 %) when the text is too wide for its box, so a big label prints the whole
   * name rather than cutting it; the width per letter is that of the printers' built-in fonts, the widest of the outputs.
   */
  private static double sized(List<LabelElement> out, double x, double y, double usableW, String text, double pt, boolean bold, Alignment align) {
    String clean = text == null ? "" : text.strip();
    double perPt = MM_PER_PT * (hasGujarati(clean) ? 0.7 : 0.68);
    double widest = usableW / Math.max(1, clean.length()) / perPt;
    return line(out, x, y, usableW, clean, Math.max(pt * 0.6, Math.min(pt, widest)), bold, align);
  }

  /** Cuts a text that is too wide for the line, using an average character width, and ends it with two dots. */
  static String fit(String text, double pt, double widthMm, boolean gujarati) {
    String clean = text.strip();
    double charMm = pt * MM_PER_PT * (gujarati ? 0.65 : 0.55);
    int max = Math.max(3, (int) (widthMm / charMm));
    return clean.length() <= max ? clean : clean.substring(0, max - 2) + "..";
  }

  private static boolean blank(String s) { return s == null || s.isBlank(); }

  private static boolean notBlank(String s) { return !blank(s); }
}
