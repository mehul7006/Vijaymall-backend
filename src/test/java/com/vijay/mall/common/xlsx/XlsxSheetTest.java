package com.vijay.mall.common.xlsx;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;

class XlsxSheetTest {
  @Test void columnNames() {
    assertThat(XlsxSheet.ref(0, 0)).isEqualTo("A1");
    assertThat(XlsxSheet.ref(4, 25)).isEqualTo("Z5");
    assertThat(XlsxSheet.ref(9, 26)).isEqualTo("AA10");
  }

  @Test void writesAWorkbookExcelCanOpen() throws Exception {
    byte[] file = new XlsxSheet("GST").set(0, 0, "A & <B>", XlsxSheet.Style.TITLE).merge(0, 0, 0, 3).set(1, 1, 1234.5, XlsxSheet.Style.NUMBER)
        .width(0, 12).toBytes();
    Map<String, String> parts = new HashMap<>();
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file))) {
      for (ZipEntry e; (e = zip.getNextEntry()) != null; ) parts.put(e.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
    }
    assertThat(parts).containsKeys("[Content_Types].xml", "_rels/.rels", "xl/workbook.xml", "xl/_rels/workbook.xml.rels", "xl/styles.xml",
        "xl/worksheets/sheet1.xml");
    String sheet = parts.get("xl/worksheets/sheet1.xml");
    assertThat(sheet).contains("A &amp; &lt;B&gt;", "<v>1234.50</v>", "<mergeCell ref=\"A1:D1\"/>", "<c r=\"B2\" s=\"2\">");
    assertThat(sheet.indexOf("<cols>")).isLessThan(sheet.indexOf("<sheetData>")); // Excel insists on this order
  }
}
