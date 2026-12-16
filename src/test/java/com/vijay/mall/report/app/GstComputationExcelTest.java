package com.vijay.mall.report.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.report.app.GstComputationService.Computation;
import com.vijay.mall.report.app.GstComputationService.Row;
import com.vijay.mall.report.app.GstComputationService.Side;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;

class GstComputationExcelTest {
  @Test void theSheetHasBothTablesTheSummaryAndCreditedTax() throws Exception {
    Row r5 = new Row(new BigDecimal("5"), 48301263, 1207721, 1207721, 0, 0);
    Row r18 = new Row(new BigDecimal("18"), 6671732, 600456, 600456, 0, 0);
    Side in = new Side(List.of(r18), r18);
    Side out = new Side(List.of(r5, r18), new Row(null, 54972995, 1808177, 1808177, 0, 0));
    Computation c = new Computation("November 2026", "Vijay Super Mall", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), in, out,
        out.total().minus(in.total()));
    byte[] file = GstComputationService.excel(c);
    Files.write(Path.of("target", "gst-computation-sample.xlsx"), file); // to open by hand
    String sheet = null;
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file))) {
      for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
        if (e.getName().equals("xl/worksheets/sheet1.xml")) sheet = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    assertThat(sheet).contains("VIJAY SUPER MALL", "GST Computation Summary", "Month : November 2026", "Inward Summary", "Outward Summary",
        "TOTAL :", "Inward Tax Details", "Outward Tax Details", "Credited Tax", "<v>483012.63</v>", "<v>12077.21</v>");
    assertThat(c.credited().taxPaise()).isEqualTo(2 * (1808177 - 600456));
  }
}
