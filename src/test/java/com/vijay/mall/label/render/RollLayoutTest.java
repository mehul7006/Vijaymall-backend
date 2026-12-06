package com.vijay.mall.label.render;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.label.LabelTestData;
import com.vijay.mall.label.domain.LabelTemplate;
import com.vijay.mall.label.domain.LabelTemplate.Kind;
import com.vijay.mall.label.domain.PrintJob;
import com.vijay.mall.label.domain.RollLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

/** Thermal rolls with 2 or 3 labels side by side (2-up / 3-up), e.g. 38 x 25 mm 2-up on a TSC TA220. */
class RollLayoutTest {
  private final GujaratiRenderer gujarati = new AwtGujaratiRenderer();
  private final LabelTemplate one = LabelTestData.thermal();
  /** 38 x 25 mm labels, two across, 2 mm apart, 1 mm from the roll's left edge: a 79 mm row. */
  private final LabelTemplate twoUp = across(2, 38, 2, 1);

  private LabelTemplate across(int columns, double w, double gap, double left) {
    return new LabelTemplate(UUID.randomUUID(), "2-up", Kind.THERMAL, w, 25, columns, 1, gap, 0, left, 0, one.barcodeType(), one.fields(),
        false);
  }

  private PrintJob job(LabelTemplate t, int... copies) {
    PrintJob.Entry[] entries = new PrintJob.Entry[copies.length];
    for (int i = 0; i < copies.length; i++) entries[i] = LabelTestData.entry(t, LabelTestData.data(""), copies[i]);
    return LabelTestData.job(t, 1, entries);
  }

  @Test void rowWidthAndColumns() {
    assertThat(RollLayout.rowWidthMm(twoUp)).isEqualTo(79.0);
    assertThat(RollLayout.columnXMm(twoUp, 0)).isEqualTo(1.0);
    assertThat(RollLayout.columnXMm(twoUp, 1)).isEqualTo(41.0);
    assertThat(RollLayout.rowWidthMm(one)).isEqualTo(one.widthMm());
    assertThat(RollLayout.rowCount(twoUp, 5)).isEqualTo(3);
    assertThat(RollLayout.rowCount(one, 5)).isEqualTo(5);
  }

  @Test void rowsFillLeftToRight_mergeIdenticalRows_andLeaveTheLastLabelsBlank() {
    // A x3, B x2 on a 2-up roll: [A A] [A B] [B -]
    assertThat(RollLayout.rows(job(twoUp, 3, 2))).containsExactly(
        new RollLayout.Row(List.of(0, 0), 1), new RollLayout.Row(List.of(0, 1), 1), new RollLayout.Row(List.of(1, -1), 1));
    // A x6 on a 2-up roll: three identical rows
    assertThat(RollLayout.rows(job(twoUp, 6))).containsExactly(new RollLayout.Row(List.of(0, 0), 3));
    // one label across: one run per variant (as before)
    assertThat(RollLayout.rows(job(one, 2, 5))).containsExactly(new RollLayout.Row(List.of(0), 2), new RollLayout.Row(List.of(1), 5));
    // 3-up, 7 labels: two full rows and one with a single label
    assertThat(RollLayout.rows(job(across(3, 32, 2, 0), 7))).containsExactly(
        new RollLayout.Row(List.of(0, 0, 0), 2), new RollLayout.Row(List.of(0, -1, -1), 1));
  }

  @Test void tspl_sizeIsTheWholeRow_andTheSecondLabelIsShiftedToItsColumn() {
    String s = new String(new TsplRenderer(gujarati).render(job(twoUp, 4, 1)), StandardCharsets.ISO_8859_1);
    assertThat(s).contains("SIZE 79 mm,25 mm").contains("PRINT 2,1").contains("PRINT 1,1");
    assertThat(s.split("CLS", -1)).hasSize(3);
    // the barcode of column 2 starts at least 40 mm (320 dots at 203 dpi) further right than column 1's
    List<Integer> xs = s.lines().filter(l -> l.startsWith("BARCODE ")).map(l -> Integer.parseInt(l.substring(8, l.indexOf(',')))).toList();
    assertThat(xs).hasSize(3);
    assertThat(xs.get(1) - xs.get(0)).isEqualTo(320);
  }

  @Test void tspl_oneAcrossIsUnchanged() {
    String s = new String(new TsplRenderer(gujarati).render(job(one, 2, 5)), StandardCharsets.ISO_8859_1);
    assertThat(s).contains("SIZE 50 mm,25 mm").contains("PRINT 2,1").contains("PRINT 5,1");
  }

  @Test void zpl_printWidthIsTheRow_andEachColumnHasItsOwnHome() {
    String s = new String(new ZplRenderer(gujarati).render(job(twoUp, 3)), StandardCharsets.US_ASCII);
    assertThat(s).contains("^PW631").contains("^LH8,0").contains("^LH328,0").contains("^PQ1,0,1,N");
    assertThat(s.split("\\^XA", -1)).hasSize(3);
  }

  @Test void pdf_onePagePerRowAtTheRowSize() throws IOException {
    byte[] pdf = new PdfLabelRenderer(gujarati).render(job(twoUp, 3, 2));
    try (PDDocument d = Loader.loadPDF(pdf)) {
      assertThat(d.getNumberOfPages()).isEqualTo(3);
      assertThat(d.getPage(0).getMediaBox().getWidth()).isEqualTo((float) (79 * 72 / 25.4), Offset.offset(0.01f));
      assertThat(d.getPage(0).getMediaBox().getHeight()).isEqualTo((float) (25 * 72 / 25.4), Offset.offset(0.01f));
    }
  }
}
