package com.vijay.mall.label.render;

import static com.vijay.mall.label.render.PrinterSupport.MM_PER_PT;
import static com.vijay.mall.label.render.PrinterSupport.alignedX;
import static com.vijay.mall.label.render.PrinterSupport.ascii;
import static com.vijay.mall.label.render.PrinterSupport.barHeightDots;
import static com.vijay.mall.label.render.PrinterSupport.dots;
import static com.vijay.mall.label.render.PrinterSupport.moduleDots;

import com.google.zxing.common.BitMatrix;
import com.vijay.mall.label.domain.LabelElement;
import com.vijay.mall.label.domain.LabelFields.Alignment;
import com.vijay.mall.label.domain.LabelTemplate;
import com.vijay.mall.label.domain.LabelTemplate.BarcodeType;
import com.vijay.mall.label.domain.PrintJob;
import com.vijay.mall.label.domain.RollLayout;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * TSPL / TSPL2 for TSC and most label printers sold as "TSPL compatible". Text uses the printer's built-in fonts 1 to 5 (the largest
 * that fits the line), barcodes the printer's own commands, and Gujarati lines are sent as {@code BITMAP} pictures, so the output
 * contains raw bytes: treat the response as bytes, not as text.
 */
@Component
public class TsplRenderer {
  /** Built-in font cell sizes at 203 dpi: number, width and height in dots. */
  private static final int[][] FONTS = {{1, 8, 12}, {2, 12, 20}, {3, 16, 24}, {4, 24, 32}, {5, 32, 48}};

  /** Largest enlargement asked of the printer (TSPL allows 1 to 10). */
  private static final int MAX_MULTIPLIER = 6;

  private final GujaratiRenderer gujarati;

  /** Creates the renderer. */
  public TsplRenderer(GujaratiRenderer gujarati) { this.gujarati = gujarati; }

  /**
   * Renders the job one row of the roll at a time: {@code SIZE} is the whole row (all the labels across the roll), each label is
   * drawn at its column, and identical rows that follow one another are one {@code PRINT n,1}. With one label across, that is one
   * block per variant ending with {@code PRINT copies,1}.
   */
  public byte[] render(PrintJob job) {
    LabelTemplate t = job.template();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    String size = "SIZE " + mm(Math.round(RollLayout.rowWidthMm(t) * 100) / 100.0) + " mm," + mm(t.heightMm()) + " mm";
    int dy = dots(job.offsetYMm(), job.dpi());
    for (RollLayout.Row row : RollLayout.rows(job)) {
      line(out, size);
      line(out, "GAP 2 mm,0 mm");
      line(out, "DIRECTION 1,0");
      line(out, "REFERENCE 0,0");
      line(out, "CLS");
      for (int c = 0; c < row.entries().size(); c++) {
        int entry = row.entries().get(c);
        if (entry < 0) continue;
        int dx = dots(RollLayout.columnXMm(t, c) + job.offsetXMm(), job.dpi());
        for (LabelElement e : job.entries().get(entry).elements()) {
          switch (e) {
            case LabelElement.Text x -> text(out, x, job.dpi(), dx, dy);
            case LabelElement.Barcode b -> barcode(out, b, job.dpi(), dx, dy);
            case LabelElement.Logo l -> logo(out, l, job.dpi(), dx, dy);
          }
        }
      }
      line(out, "PRINT " + row.repeat() + ",1");
    }
    return out.toByteArray();
  }

  private static String mm(double v) { return v == Math.rint(v) ? Long.toString((long) v) : Double.toString(v); }

  private static void line(ByteArrayOutputStream out, String text) { out.writeBytes((text + "\r\n").getBytes(StandardCharsets.ISO_8859_1)); }

  private void text(ByteArrayOutputStream out, LabelElement.Text t, int dpi, int dx, int dy) {
    int x = Math.max(0, dots(t.xMm(), dpi) + dx);
    int y = Math.max(0, dots(t.yMm(), dpi) + dy);
    int boxW = dots(t.widthMm(), dpi);
    if (t.gujarati()) {
      GujaratiRenderer.Bitmap bmp = gujarati.render(t.text(), t.fontPt(), t.bold(), dpi, t.widthMm());
      out.writeBytes(("BITMAP " + alignedX(x, boxW, bmp.width(), t.align()) + "," + y + "," + bmp.rowBytes() + "," + bmp.height() + ",0,")
          .getBytes(StandardCharsets.ISO_8859_1));
      out.writeBytes(bmp.packed(false));
      out.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
      return;
    }
    int wanted = dots(t.fontPt() * MM_PER_PT, dpi);
    String text = ascii(t.text());
    // the tallest built-in font, enlarged by the printer's multipliers when the line asks for more than font 5, in which the whole
    // text still fits the line; on a tie the plainer one (smaller multiplier); a text too long even for the smallest is cut
    // every font and enlargement that fits: no taller than asked, the whole text inside the line, letters no narrower than half their
    // height so an enlarged font keeps its shape
    List<int[]> fits = new ArrayList<>();
    for (int m = 1; m <= MAX_MULTIPLIER; m++) {
      for (int[] f : FONTS) {
        for (int w = Math.max(1, m - 1); w <= m; w++) {
          int h = f[2] * m, width = text.length() * f[1] * w;
          if (h <= wanted * 1.25 && width <= boxW && f[1] * w * 2 >= h) fits.add(new int[] {f[0], f[1], w, m, h, width});
        }
      }
    }
    // the tallest; but a bigger font less enlarged is sharper than a small one blown up, so anything at least 80 % as tall with a
    // smaller enlargement wins
    int tallest = fits.stream().mapToInt(c -> c[4]).max().orElse(0);
    int[] pick = fits.stream().filter(c -> c[4] * 5 >= tallest * 4)
        .min(Comparator.<int[]>comparingInt(c -> c[3]).thenComparingInt(c -> -c[4]).thenComparingInt(c -> -c[5])).orElse(null);
    int[] font = pick == null ? FONTS[0] : FONTS[pick[0] - 1];
    int xm = pick == null ? 1 : pick[2], ym = pick == null ? 1 : pick[3];
    int maxChars = Math.max(1, boxW / (font[1] * xm));
    if (text.length() > maxChars) text = text.substring(0, maxChars);
    int left = alignedX(x, boxW, text.length() * font[1] * xm, t.align());
    line(out, "TEXT " + left + "," + y + ",\"" + font[0] + "\",0," + xm + "," + ym + ",\"" + text + "\"");
  }

  /** The shop logo as a {@code BITMAP} picture (a cleared bit is ink). */
  private static void logo(ByteArrayOutputStream out, LabelElement.Logo l, int dpi, int dx, int dy) {
    LogoBitmap.Placed p = LogoBitmap.of(l, dpi, dx, dy);
    if (p == null) return;
    out.writeBytes(("BITMAP " + p.x() + "," + p.y() + "," + p.bitmap().rowBytes() + "," + p.bitmap().height() + ",0,").getBytes(StandardCharsets.ISO_8859_1));
    out.writeBytes(p.bitmap().packed(false));
    out.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
  }

  private void barcode(ByteArrayOutputStream out, LabelElement.Barcode b, int dpi, int dx, int dy) {
    BitMatrix bits = BarcodeBits.encode(b.type(), b.payload());
    int module = moduleDots(b, bits, dpi);
    int x = alignedX(Math.max(0, dots(b.xMm(), dpi) + dx), dots(b.widthMm(), dpi), module * bits.getWidth(), Alignment.CENTER);
    int y = Math.max(0, dots(b.yMm(), dpi) + dy);
    if (b.type() == BarcodeType.QR) {
      line(out, "QRCODE " + x + "," + y + ",M," + Math.min(10, module) + ",A,0,\"" + ascii(b.payload()) + "\"");
      return;
    }
    String name = b.type() == BarcodeType.EAN13 ? "EAN13" : "128";
    line(out, "BARCODE " + x + "," + y + ",\"" + name + "\"," + barHeightDots(b, dpi) + ",1,0," + module + "," + module * 2 + ",\""
        + ascii(b.payload()) + "\"");
  }
}
