package com.vijay.mall.common.xlsx;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A one-sheet Excel file (.xlsx) written by hand: texts, numbers with two decimals, bold, a centred title style, merged cells and column
 * widths. Enough for printed-style reports; no formulas.
 */
public final class XlsxSheet {
  /** How a cell looks. */
  public enum Style {
    NORMAL(0), BOLD(1), NUMBER(2), BOLD_NUMBER(3), TITLE(4), HEADER(5);

    final int xf;

    Style(int xf) { this.xf = xf; }
  }

  private record Cell(Object value, Style style) {}

  private final String name;
  private final TreeMap<Integer, TreeMap<Integer, Cell>> rows = new TreeMap<>();
  private final List<String> merges = new ArrayList<>();
  private final TreeMap<Integer, Double> widths = new TreeMap<>();

  /** A sheet with this tab name (at most 31 characters are kept). */
  public XlsxSheet(String name) { this.name = name.length() > 31 ? name.substring(0, 31) : name; }

  /** Puts a text or number (any {@link Number}) at a 0-based row and column. */
  public XlsxSheet set(int row, int col, Object value, Style style) {
    rows.computeIfAbsent(row, r -> new TreeMap<>()).put(col, new Cell(value, style));
    return this;
  }

  /** Merges a block of cells (0-based, inclusive). */
  public XlsxSheet merge(int row1, int col1, int row2, int col2) {
    merges.add(ref(row1, col1) + ":" + ref(row2, col2));
    return this;
  }

  /** Width of a column in characters. */
  public XlsxSheet width(int col, double chars) {
    widths.put(col, chars);
    return this;
  }

  /** The cell name, for example {@code B3} for row 2, column 1. */
  public static String ref(int row, int col) { return column(col) + (row + 1); }

  static String column(int col) {
    StringBuilder s = new StringBuilder();
    for (int c = col + 1; c > 0; c = (c - 1) / 26) s.insert(0, (char) ('A' + (c - 1) % 26));
    return s.toString();
  }

  /** The finished file. */
  public byte[] toBytes() {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      put(zip, "[Content_Types].xml", """
          <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
          <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
          <Default Extension="xml" ContentType="application/xml"/>
          <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
          <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
          <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
          </Types>""");
      put(zip, "_rels/.rels", """
          <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
          </Relationships>""");
      put(zip, "xl/workbook.xml", """
          <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
          <sheets><sheet name="%s" sheetId="1" r:id="rId1"/></sheets>
          </workbook>""".formatted(esc(name)));
      put(zip, "xl/_rels/workbook.xml.rels", """
          <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
          <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
          </Relationships>""");
      put(zip, "xl/styles.xml", """
          <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
          <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
          <numFmts count="1"><numFmt numFmtId="164" formatCode="#,##0.00"/></numFmts>
          <fonts count="3"><font><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="14"/><name val="Calibri"/></font></fonts>
          <fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>
          <borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>
          <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
          <cellXfs count="6">
          <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
          <xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/>
          <xf numFmtId="164" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
          <xf numFmtId="164" fontId="1" fillId="0" borderId="0" xfId="0" applyNumberFormat="1" applyFont="1"/>
          <xf numFmtId="0" fontId="2" fillId="0" borderId="0" xfId="0" applyFont="1" applyAlignment="1"><alignment horizontal="center"/></xf>
          <xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1" applyAlignment="1"><alignment horizontal="center"/></xf>
          </cellXfs>
          <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>
          </styleSheet>""");
      put(zip, "xl/worksheets/sheet1.xml", sheetXml());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bytes.toByteArray();
  }

  private String sheetXml() {
    StringBuilder x = new StringBuilder("""
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""");
    if (!widths.isEmpty()) {
      x.append("<cols>");
      widths.forEach((c, w) -> x.append(String.format(Locale.ROOT, "<col min=\"%d\" max=\"%d\" width=\"%.1f\" customWidth=\"1\"/>", c + 1, c + 1, w)));
      x.append("</cols>");
    }
    x.append("<sheetData>");
    rows.forEach((r, cells) -> {
      x.append("<row r=\"").append(r + 1).append("\">");
      cells.forEach((c, cell) -> {
        String ref = ref(r, c);
        if (cell.value() instanceof Number n) {
          x.append("<c r=\"").append(ref).append("\" s=\"").append(cell.style().xf).append("\"><v>")
              .append(n instanceof Double || n instanceof Float ? String.format(Locale.ROOT, "%.2f", n.doubleValue()) : n.toString())
              .append("</v></c>");
        } else {
          x.append("<c r=\"").append(ref).append("\" s=\"").append(cell.style().xf).append("\" t=\"inlineStr\"><is><t>")
              .append(esc(String.valueOf(cell.value()))).append("</t></is></c>");
        }
      });
      x.append("</row>");
    });
    x.append("</sheetData>");
    if (!merges.isEmpty()) {
      x.append("<mergeCells count=\"").append(merges.size()).append("\">");
      merges.forEach(m -> x.append("<mergeCell ref=\"").append(m).append("\"/>"));
      x.append("</mergeCells>");
    }
    return x.append("</worksheet>").toString();
  }

  private static void put(ZipOutputStream zip, String path, String text) throws IOException {
    zip.putNextEntry(new ZipEntry(path));
    zip.write(text.strip().getBytes(StandardCharsets.UTF_8));
    zip.closeEntry();
  }

  private static String esc(String s) {
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
  }
}
