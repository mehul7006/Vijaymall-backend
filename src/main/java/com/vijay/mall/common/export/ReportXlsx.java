package com.vijay.mall.common.export;

import com.vijay.mall.common.export.ReportDoc.Block;
import com.vijay.mall.common.export.ReportDoc.Facts;
import com.vijay.mall.common.export.ReportDoc.Money;
import com.vijay.mall.common.export.ReportDoc.Note;
import com.vijay.mall.common.export.ReportDoc.Table;
import com.vijay.mall.common.xlsx.XlsxSheet;
import com.vijay.mall.common.xlsx.XlsxSheet.Style;
import java.util.List;

/** Writes a {@link ReportDoc} as one Excel sheet: amounts are real numbers (rupees, two decimals) so they can be added up in Excel. */
final class ReportXlsx {
  private ReportXlsx() {}

  static byte[] render(ReportDoc d) {
    XlsxSheet x = new XlsxSheet(d.title().replaceAll("[\\[\\]:*?/\\\\]", " "));
    int widest = 2;
    for (Block b : d.blocks()) if (b instanceof Table t) widest = Math.max(widest, t.cols().size());
    double[] width = new double[widest];
    int row = 0;
    x.set(row++, 0, d.shopName().isEmpty() ? d.title() : d.shopName() + " - " + d.title(), Style.TITLE);
    if (!d.period().isEmpty()) x.set(row++, 0, d.period(), Style.BOLD);
    for (Block b : d.blocks()) {
      row++;
      switch (b) {
        case Facts f -> {
          if (!f.title().isEmpty()) x.set(row++, 0, f.title(), Style.HEADER);
          for (var fact : f.facts()) {
            x.set(row, 0, fact.label(), Style.NORMAL);
            cell(x, row++, 1, fact.value(), true);
            width[0] = Math.max(width[0], fact.label().length());
          }
        }
        case Table t -> {
          if (!t.title().isEmpty()) x.set(row++, 0, t.title(), Style.HEADER);
          for (int c = 0; c < t.cols().size(); c++) {
            x.set(row, c, t.cols().get(c).name(), Style.BOLD);
            width[c] = Math.max(width[c], t.cols().get(c).name().length());
          }
          row++;
          for (List<Object> r : t.rows()) row = line(x, row, r, false, width);
          if (t.total() != null) row = line(x, row, t.total(), true, width);
        }
        case Note n -> x.set(row++, 0, n.text(), Style.NORMAL);
      }
    }
    for (int c = 0; c < width.length; c++) x.width(c, Math.min(60, Math.max(10, width[c] + 2)));
    return x.toBytes();
  }

  private static int line(XlsxSheet x, int row, List<Object> cells, boolean bold, double[] width) {
    for (int c = 0; c < cells.size(); c++) {
      Object v = cells.get(c);
      cell(x, row, c, v, bold);
      if (c < width.length && v != null) width[c] = Math.max(width[c], Math.min(60, String.valueOf(v instanceof Money m ? m.paise() / 100 : v).length() + 3));
    }
    return row + 1;
  }

  private static void cell(XlsxSheet x, int row, int col, Object v, boolean bold) {
    if (v == null) return;
    switch (v) {
      case Money m -> x.set(row, col, m.paise() / 100.0, bold ? Style.BOLD_NUMBER : Style.NUMBER);
      case Number n -> x.set(row, col, n, bold ? Style.BOLD : Style.NORMAL);
      default -> x.set(row, col, String.valueOf(v), bold ? Style.BOLD : Style.NORMAL);
    }
  }
}
