package com.vijay.mall.label.render;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.label.LabelTestData;
import com.vijay.mall.label.domain.LabelData;
import com.vijay.mall.label.domain.LabelElement;
import com.vijay.mall.label.domain.LabelFields;
import com.vijay.mall.label.domain.LabelFields.Alignment;
import com.vijay.mall.label.domain.LabelFields.NameLanguage;
import com.vijay.mall.label.domain.LabelLayout;
import com.vijay.mall.label.domain.LabelTemplate;
import com.vijay.mall.label.domain.LabelTemplate.BarcodeType;
import com.vijay.mall.label.domain.LabelTemplate.Kind;
import com.vijay.mall.label.domain.PrintJob;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;

/** The ready-made sizes of migration V188: the shop's two rolls (34 x 20 mm three across, 100 x 50 mm) and the A4 sticker sheets. */
class ShopRollsTest {
  private final GujaratiRenderer gujarati = new AwtGujaratiRenderer();
  private static final LabelTemplate ROLL_3420 = template(Kind.THERMAL, 34, 20, 3, 1, 0, 0, 0, 0, 7);
  private static final LabelTemplate ROLL_10050 = template(Kind.THERMAL, 100, 50, 1, 1, 0, 0, 0, 0, 14);
  private static final List<LabelTemplate> ALL = List.of(ROLL_3420, ROLL_10050, template(Kind.SHEET, 46, 11.1, 4, 21, 4.7, 1.6, 5.95, 15.95, 5),
      template(Kind.SHEET, 38.1, 21.2, 5, 13, 2.5, 0, 4.75, 10.7, 7), template(Kind.SHEET, 48, 24, 4, 12, 0, 0, 9, 4.5, 7));

  private static LabelTemplate template(Kind kind, double w, double h, int columns, int rows, double gapX, double gapY, double left, double top, int font) {
    return new LabelTemplate(UUID.randomUUID(), w + "x" + h, kind, w, h, columns, rows, gapX, gapY, left, top, BarcodeType.EAN13,
        new LabelFields(false, NameLanguage.EN, true, true, true, false, false, false, false, font, Alignment.CENTER), true);
  }

  private static LabelData rice() { return new LabelData("", "Basmati Rice", "", "1 kg", 150000, 12500, null, null, null, null, "8901000000019"); }

  private static PrintJob.Entry entry(LabelTemplate t, int copies) { return LabelTestData.entry(t, rice(), copies); }

  private String tspl(PrintJob job) { return new String(new TsplRenderer(gujarati).render(job), StandardCharsets.ISO_8859_1); }

  @Test void everySizeHoldsNameMrpPriceAndBarcodeInsideTheLabel() throws Exception {
    for (LabelTemplate t : ALL) {
      LabelLayout.Layout l = LabelLayout.layout(t, rice());
      assertThat(l.fits()).as(t.name()).isTrue();
      assertThat(l.elements()).as(t.name()).anyMatch(LabelElement.Barcode.class::isInstance);
      for (LabelElement e : l.elements()) {
        double right = e instanceof LabelElement.Text x ? x.xMm() + x.widthMm() : ((LabelElement.Barcode) e).xMm() + ((LabelElement.Barcode) e).widthMm();
        double bottom = e instanceof LabelElement.Text x ? x.yMm() + x.heightMm() : ((LabelElement.Barcode) e).yMm() + ((LabelElement.Barcode) e).heightMm();
        assertThat(right).as(t.name()).isLessThanOrEqualTo(t.widthMm());
        assertThat(bottom).as(t.name()).isLessThanOrEqualTo(t.heightMm());
      }
      if (t.kind() == Kind.SHEET) {
        assertThat(t.marginLeftMm() + t.columns() * t.widthMm() + (t.columns() - 1) * t.gapXMm()).isLessThanOrEqualTo(210.0);
        assertThat(t.marginTopMm() + t.rows() * t.heightMm() + (t.rows() - 1) * t.gapYMm()).isLessThanOrEqualTo(297.0);
      }
      // pictures to look at: target/labels/*.png
      byte[] pdf = new PdfLabelRenderer(gujarati).render(LabelTestData.job(t, 1, entry(t, t.perPage())));
      Files.createDirectories(Path.of("target/labels"));
      try (var doc = Loader.loadPDF(pdf)) {
        assertThat(doc.getNumberOfPages()).isEqualTo(1);
        javax.imageio.ImageIO.write(new PDFRenderer(doc).renderImageWithDPI(0, t.kind() == Kind.SHEET ? 110 : 203), "png", Path.of("target/labels/" + t.name() + ".png").toFile());
      }
    }
  }

  @Test void oneStickerOfTheThreeAcrossRollUsesOneRow() {
    String s = tspl(LabelTestData.job(ROLL_3420, 1, entry(ROLL_3420, 1)));
    assertThat(s).startsWith("SIZE 102 mm,20 mm\r\nGAP 2 mm,0 mm\r\n").endsWith("PRINT 1,1\r\n");
    assertThat(s.split("BARCODE ", -1)).hasSize(2);
    assertThat(s).contains("\"Basmati Rice 1 kg\"").contains("\"MRP 1500.00\"").contains("\"Rs 125.00\"");
    // everything stays on the first sticker (34 mm = 272 dots)
    s.lines().filter(x -> x.startsWith("TEXT ") || x.startsWith("BARCODE "))
        .forEach(x -> assertThat(Integer.parseInt(x.split("[ ,]")[1])).isBetween(0, 271));
  }

  @Test void sevenRowsOfThreeAreTwentyOneStickers() {
    String s = tspl(LabelTestData.job(ROLL_3420, 1, entry(ROLL_3420, 21)));
    assertThat(s.split("BARCODE ", -1)).hasSize(4);
    assertThat(s).endsWith("PRINT 7,1\r\n");
  }

  @Test void theOffsetMovesThePrintAndNeverLeavesTheRoll() {
    PrintJob plain = LabelTestData.job(ROLL_3420, 1, entry(ROLL_3420, 3));
    String moved = tspl(new PrintJob(ROLL_3420, 203, 1, plain.entries(), 2, 1));
    int[] a = firstText(tspl(plain)), b = firstText(moved);
    assertThat(b[0] - a[0]).isEqualTo(16);
    assertThat(b[1] - a[1]).isEqualTo(8);
    assertThat(moved).startsWith("SIZE 102 mm,20 mm");
    PrintJob back = new PrintJob(ROLL_3420, 203, 1, plain.entries(), -10, -10);
    assertThat(tspl(back)).doesNotContain("TEXT -").doesNotContain(",-").doesNotContain("BARCODE -");
    String zpl = new String(new ZplRenderer(gujarati).render(back), StandardCharsets.US_ASCII);
    assertThat(zpl).doesNotContain("^FO-").doesNotContain(",-");
    assertThat(new String(new ZplRenderer(gujarati).render(plain), StandardCharsets.US_ASCII)).contains("^LH272,0").contains("^LH543,0");
  }

  private static int[] firstText(String tspl) {
    String[] p = tspl.lines().filter(l -> l.startsWith("TEXT ")).findFirst().orElseThrow().substring(5).split(",");
    return new int[] {Integer.parseInt(p[0]), Integer.parseInt(p[1])};
  }

  @Test void aLongNameKeepsItsPackSize() {
    LabelData d = new LabelData("", "Very Long Premium Product Name Of Some Brand", "", "500 g", 9000, 8000, null, null, null, null, "8901000000019");
    assertThat(LabelLayout.layout(ROLL_3420, d).elements().get(0)).isInstanceOfSatisfying(LabelElement.Text.class,
        x -> assertThat(x.text()).endsWith(".. 500 g"));
  }
}
