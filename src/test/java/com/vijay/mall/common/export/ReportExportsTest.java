package com.vijay.mall.common.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.vijay.mall.common.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class ReportExportsTest {
  private ReportDoc doc(int rows) {
    List<List<Object>> r = new ArrayList<>();
    for (int i = 1; i <= rows; i++) {
      r.add(ReportDoc.row("VSM/2026-27/" + i, i % 3 == 0 ? "ઘઉં નો લોટ " + i : "Basmati Rice " + i, i, ReportDoc.money(123_456L * i), null));
    }
    return ReportDoc.builder("Test report", "Vijay Super Mall", ReportExports.period(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 18)))
        .facts("Summary", List.of(new ReportDoc.Fact("Cash received", ReportDoc.money(1_23_45_678L)), new ReportDoc.Fact("Bills", 42)))
        .table("Bills", List.of(ReportDoc.text("Bill"), ReportDoc.text("Item"), ReportDoc.num("Qty"), ReportDoc.num("Amount"), ReportDoc.text("Note")),
            r, ReportDoc.row("Total", null, rows, ReportDoc.money(999_999L), null))
        .note("Amounts are in rupees.")
        .build();
  }

  @Test void pdfHasEveryPageTheTitleIndianGroupingAndPageNumbers() throws Exception {
    byte[] pdf = ReportExports.pdf(doc(120));
    assertThat(new String(pdf, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
    try (var d = Loader.loadPDF(pdf)) {
      assertThat(d.getNumberOfPages()).isGreaterThan(2);
      String text = new PDFTextStripper().getText(d);
      assertThat(text).contains("Test report", "Vijay Super Mall", "01-12-2026 to 18-12-2026", "Rs 1,23,456.78", "1,48,147.20",
          "Page 1 of " + d.getNumberOfPages(), "Basmati Rice 1", "Total", "Amounts are in rupees.");
      // the heading row is repeated on the next page
      var strip = new PDFTextStripper();
      strip.setStartPage(2);
      strip.setEndPage(2);
      assertThat(strip.getText(d)).contains("Bill", "Amount", "Test report");
    }
  }

  @Test void excelIsAWorkbookAndOnlyPdfOrXlsxAreAccepted() {
    byte[] x = ReportExports.xlsx(doc(5));
    assertThat(new String(x, 0, 2, StandardCharsets.ISO_8859_1)).isEqualTo("PK");
    var res = ReportExports.download(doc(1), "excel", "DAY BOOK 2026");
    assertThat(res.getHeaders().getContentDisposition().getFilename()).isEqualTo("DAY_BOOK_2026.xlsx");
    assertThat(ReportExports.download(doc(1), "PDF", "x").getHeaders().getContentType().toString()).isEqualTo("application/pdf");
    assertThatThrownBy(() -> ReportExports.download(doc(1), "doc", "x")).isInstanceOf(ApiException.class);
  }
}
