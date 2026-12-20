package com.vijay.mall.common.export;

import com.vijay.mall.common.export.ReportDoc.Block;
import com.vijay.mall.common.export.ReportDoc.Fact;
import com.vijay.mall.common.export.ReportDoc.Facts;
import com.vijay.mall.common.export.ReportDoc.Money;
import com.vijay.mall.common.export.ReportDoc.Note;
import com.vijay.mall.common.export.ReportDoc.Table;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.font.FontRenderContext;
import java.awt.font.TextAttribute;
import java.awt.font.TextLayout;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.text.AttributedString;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

/**
 * Writes a {@link ReportDoc} as an A4 PDF (landscape when a table has many columns): the title, shop and period on every page, tables whose
 * headings repeat on each page, light stripes, a bold total row, and "Page x of y". Gujarati text is drawn as a sharp picture (the PDF
 * fonts cannot join Gujarati letters); the rupee sign is written "Rs".
 */
final class ReportPdf {
  private static final float MARGIN = 28;
  private static final float BODY = 8.2f;
  private static final Color STRIPE = new Color(0xF3, 0xF4, 0xF8);
  private static final Color HEAD = new Color(0xE4, 0xE8, 0xF3);
  private static final Color INK = new Color(0x1E, 0x23, 0x3B);
  private static final Color MUTED = new Color(0x6B, 0x70, 0x86);
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("dd-MM-yyyy hh:mm a");
  private static volatile Font gujarati;

  private final ReportDoc doc;
  private final PDDocument pdf = new PDDocument();
  private final PDFont regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
  private final PDFont bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
  private final PDRectangle size;
  private PDPageContentStream out;
  private float y;

  private ReportPdf(ReportDoc doc) {
    this.doc = doc;
    int widest = 0;
    for (Block b : doc.blocks()) if (b instanceof Table t) widest = Math.max(widest, t.cols().size());
    this.size = widest > 7 ? new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth()) : PDRectangle.A4;
  }

  static byte[] render(ReportDoc doc) {
    try {
      return new ReportPdf(doc).write();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private float usable() { return size.getWidth() - 2 * MARGIN; }

  private byte[] write() throws IOException {
    try (pdf) {
      newPage();
      for (Block b : doc.blocks()) {
        switch (b) {
          case Facts f -> facts(f);
          case Table t -> table(t);
          case Note n -> note(n.text());
        }
      }
      out.close();
      footers();
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      pdf.save(bytes);
      return bytes.toByteArray();
    }
  }

  // ------------------------------------------------------------------ pages

  private void newPage() throws IOException {
    if (out != null) out.close();
    PDPage page = new PDPage(size);
    pdf.addPage(page);
    out = new PDPageContentStream(pdf, page);
    y = size.getHeight() - MARGIN;
    text(doc.title(), MARGIN, y - 12, bold, 13, INK);
    String right = doc.shopName();
    if (!right.isEmpty()) text(right, MARGIN + usable() - width(right, bold, 10), y - 11, bold, 10, INK);
    y -= 18;
    if (!doc.period().isEmpty()) {
      text(doc.period(), MARGIN, y - 9, regular, 9, MUTED);
      y -= 13;
    }
    line(MARGIN, y - 3, MARGIN + usable(), y - 3, new Color(0xC9, 0xCE, 0xDD), 0.8f);
    y -= 12;
  }

  private void need(float h) throws IOException {
    if (y - h < MARGIN + 16) newPage();
  }

  private void footers() throws IOException {
    int n = pdf.getNumberOfPages();
    String stamp = "Printed " + LocalDateTime.now(ZoneId.of("Asia/Kolkata")).format(STAMP);
    for (int i = 0; i < n; i++) {
      try (PDPageContentStream s = new PDPageContentStream(pdf, pdf.getPage(i), PDPageContentStream.AppendMode.APPEND, true, true)) {
        out = s;
        text(stamp, MARGIN, MARGIN - 8, regular, 7.5f, MUTED);
        String page = "Page " + (i + 1) + " of " + n;
        text(page, MARGIN + usable() - width(page, regular, 7.5f), MARGIN - 8, regular, 7.5f, MUTED);
      }
    }
  }

  // ------------------------------------------------------------------ blocks

  private void heading(String title) throws IOException {
    if (title.isEmpty()) return;
    need(40);
    text(title, MARGIN, y - 10, bold, 10.5f, INK);
    y -= 16;
  }

  private void facts(Facts f) throws IOException {
    heading(f.title());
    int per = size.getWidth() > size.getHeight() ? 5 : 4;
    float w = usable() / per;
    List<Fact> all = f.facts();
    for (int i = 0; i < all.size(); i += per) {
      need(28);
      for (int j = 0; j < per && i + j < all.size(); j++) {
        Fact fact = all.get(i + j);
        float x = MARGIN + j * w;
        cell(fit(fact.label(), w - 6, regular, 7.5f), x, y - 8, w - 6, regular, 7.5f, MUTED, false);
        cell(fit(show(fact.value(), true), w - 6, bold, 10), x, y - 20, w - 6, bold, 10, INK, false);
      }
      y -= 28;
    }
    y -= 6;
  }

  private void note(String text) throws IOException {
    for (String l : wrap(clean(text), usable(), regular, 8)) {
      need(12);
      cell(l, MARGIN, y - 8, usable(), regular, 8, MUTED, false);
      y -= 11;
    }
    y -= 4;
  }

  private void table(Table t) throws IOException {
    heading(t.title());
    int n = t.cols().size();
    if (n == 0) return;
    // each column as wide as its widest text, then all scaled to the page; letters get smaller (not below 6 pt) before text is cut
    float[] w = new float[n];
    for (int c = 0; c < n; c++) w[c] = width(t.cols().get(c).name(), bold, BODY);
    List<List<Object>> all = new ArrayList<>(t.rows());
    if (t.total() != null) all.add(t.total());
    for (List<Object> r : all) {
      for (int c = 0; c < n && c < r.size(); c++) w[c] = Math.max(w[c], Math.min(usable() * 0.4f, width(show(r.get(c), false), bold, BODY)));
    }
    float sum = 0;
    for (int c = 0; c < n; c++) sum += (w[c] += 8);
    float font = BODY;
    if (sum > usable()) font = Math.max(6, BODY * usable() / sum);
    float scale = usable() / (sum * font / BODY);
    for (int c = 0; c < n; c++) w[c] = w[c] * font / BODY * scale;
    float rowH = font * 2.05f;

    header(t, w, font, rowH);
    int i = 0;
    for (List<Object> r : t.rows()) {
      if (y - rowH < MARGIN + 16) {
        newPage();
        header(t, w, font, rowH);
      }
      if (i++ % 2 == 1) fill(MARGIN, y - rowH, usable(), rowH, STRIPE);
      row(t, r, w, font, rowH, false);
    }
    if (t.total() != null) {
      need(rowH + 2);
      fill(MARGIN, y - rowH, usable(), rowH, HEAD);
      row(t, t.total(), w, font, rowH, true);
    }
    line(MARGIN, y, MARGIN + usable(), y, new Color(0xC9, 0xCE, 0xDD), 0.6f);
    y -= 14;
  }

  private void header(Table t, float[] w, float font, float rowH) throws IOException {
    need(rowH * 2);
    fill(MARGIN, y - rowH, usable(), rowH, HEAD);
    float x = MARGIN;
    for (int c = 0; c < w.length; c++) {
      boolean right = t.cols().get(c).right();
      cell(fit(t.cols().get(c).name(), w[c] - 6, bold, font), x + 3, y - rowH + rowH * 0.34f, w[c] - 6, bold, font, INK, right);
      x += w[c];
    }
    y -= rowH;
  }

  private void row(Table t, List<Object> r, float[] w, float font, float rowH, boolean strong) throws IOException {
    float x = MARGIN;
    PDFont f = strong ? bold : regular;
    for (int c = 0; c < w.length; c++) {
      Object v = c < r.size() ? r.get(c) : null;
      if (v != null) {
        boolean right = t.cols().get(c).right() || v instanceof Money || v instanceof Number;
        cell(fit(show(v, false), w[c] - 6, f, font), x + 3, y - rowH + rowH * 0.34f, w[c] - 6, f, font, INK, right);
      }
      x += w[c];
    }
    y -= rowH;
  }

  // ------------------------------------------------------------------ text

  /** A value as printed: amounts with Indian grouping and two decimals ("Rs" in front only in summary figures). */
  static String show(Object v, boolean rupee) {
    if (v == null) return "";
    if (v instanceof Money m) {
      long p = m.paise(), a = Math.abs(p);
      String s = (p < 0 ? "-" : "") + (rupee ? "Rs " : "") + group(a / 100) + "." + String.format("%02d", a % 100);
      return s;
    }
    if (v instanceof Double d) return d == Math.rint(d) ? Long.toString(d.longValue()) : String.format("%.2f", d);
    return clean(String.valueOf(v));
  }

  private static String group(long r) {
    String s = Long.toString(r);
    if (s.length() <= 3) return s;
    String last = s.substring(s.length() - 3), rest = s.substring(0, s.length() - 3);
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < rest.length(); i++) {
      if (i > 0 && (rest.length() - i) % 2 == 0) b.append(',');
      b.append(rest.charAt(i));
    }
    return b + "," + last;
  }

  private static String clean(String s) { return s.replace("₹", "Rs ").replace(' ', ' ').replace("\t", " "); }

  private static boolean plain(String s) {
    for (int i = 0; i < s.length(); i++) {
      char ch = s.charAt(i);
      if (ch > 0xFF && "–—‘’“”•…€".indexOf(ch) < 0) return false;
    }
    return true;
  }

  private float width(String s, PDFont f, float pt) throws IOException {
    if (s.isEmpty()) return 0;
    if (!plain(s)) return awtWidth(s, pt);
    return f.getStringWidth(s) / 1000 * pt;
  }

  /** The text shortened with "..." to fit {@code max} points. */
  private String fit(String s, float max, PDFont f, float pt) throws IOException {
    if (width(s, f, pt) <= max) return s;
    int lo = 0, hi = s.length();
    while (lo < hi) {
      int mid = (lo + hi + 1) / 2;
      if (width(s.substring(0, mid) + "...", f, pt) <= max) lo = mid;
      else hi = mid - 1;
    }
    return s.substring(0, lo) + "...";
  }

  private List<String> wrap(String s, float max, PDFont f, float pt) throws IOException {
    List<String> lines = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    for (String word : s.split(" ")) {
      String next = cur.isEmpty() ? word : cur + " " + word;
      if (width(next, f, pt) > max && !cur.isEmpty()) {
        lines.add(cur.toString());
        cur = new StringBuilder(word);
      } else {
        cur = new StringBuilder(next);
      }
    }
    if (!cur.isEmpty()) lines.add(cur.toString());
    return lines;
  }

  private void cell(String s, float x, float baseline, float w, PDFont f, float pt, Color c, boolean right) throws IOException {
    if (s.isEmpty()) return;
    float tw = width(s, f, pt);
    float left = right ? x + w - tw : x;
    if (plain(s)) text(s, left, baseline, f, pt, c);
    else picture(s, left, baseline, pt, f == bold, c);
  }

  private void text(String s, float x, float baseline, PDFont f, float pt, Color c) throws IOException {
    out.beginText();
    out.setNonStrokingColor(c);
    out.setFont(f, pt);
    out.newLineAtOffset(x, baseline);
    out.showText(s);
    out.endText();
  }

  private void fill(float x, float yy, float w, float h, Color c) throws IOException {
    out.setNonStrokingColor(c);
    out.addRect(x, yy, w, h);
    out.fill();
  }

  private void line(float x1, float y1, float x2, float y2, Color c, float width) throws IOException {
    out.setStrokingColor(c);
    out.setLineWidth(width);
    out.moveTo(x1, y1);
    out.lineTo(x2, y2);
    out.stroke();
  }

  // ------------------------------------------------------------------ Gujarati as a picture

  private static Font gujaratiFont() {
    Font f = gujarati;
    if (f == null) {
      try (InputStream in = ReportPdf.class.getResourceAsStream("/fonts/NotoSansGujarati.ttf")) {
        f = in == null ? new Font(Font.SANS_SERIF, Font.PLAIN, 1) : Font.createFont(Font.TRUETYPE_FONT, in);
      } catch (Exception e) {
        f = new Font(Font.SANS_SERIF, Font.PLAIN, 1);
      }
      gujarati = f;
    }
    return f;
  }

  private static AttributedString styled(String s, float pt, boolean strong) {
    AttributedString a = new AttributedString(s);
    Font latin = new Font(Font.SANS_SERIF, strong ? Font.BOLD : Font.PLAIN, 1).deriveFont(pt);
    Font guj = gujaratiFont().deriveFont(strong ? Font.BOLD : Font.PLAIN, pt);
    for (int i = 0; i < s.length(); i++) {
      boolean g = s.charAt(i) >= 0x0A80 && s.charAt(i) <= 0x0AFF;
      a.addAttribute(TextAttribute.FONT, g ? guj : latin, i, i + 1);
    }
    return a;
  }

  private static final FontRenderContext FRC = new FontRenderContext(null, true, true);

  private static float awtWidth(String s, float pt) {
    return (float) new TextLayout(styled(s, pt, false).getIterator(), FRC).getAdvance();
  }

  private void picture(String s, float x, float baseline, float pt, boolean strong, Color c) throws IOException {
    int k = 4; // drawn at 4x and shrunk for sharp print
    TextLayout layout = new TextLayout(styled(s, pt * k, strong).getIterator(), FRC);
    int w = Math.max(1, (int) Math.ceil(layout.getAdvance()) + 2);
    int asc = (int) Math.ceil(layout.getAscent()), h = Math.max(1, asc + (int) Math.ceil(layout.getDescent()) + 2);
    BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
    Graphics2D g = img.createGraphics();
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
    g.setColor(c);
    layout.draw(g, 1, asc + 1);
    g.dispose();
    PDImageXObject pic = LosslessFactory.createFromImage(pdf, img);
    float descent = (h - asc - 1) / (float) k;
    out.drawImage(pic, x, baseline - descent, w / (float) k, h / (float) k);
  }
}
