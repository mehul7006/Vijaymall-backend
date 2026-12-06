package com.vijay.mall.label.domain;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Where the labels of a THERMAL print sit on the roll. A roll can carry 1 to 3 labels side by side ("2-up", "3-up"): the printer
 * prints one row of the roll at a time, so a print is a list of rows, each holding up to {@code columns} labels. The first label of
 * a row starts {@code marginLeftMm} from the left edge of the roll and the labels are {@code gapXMm} apart. Labels are placed in
 * print order, left to right; when the last row is not full its remaining labels stay blank.
 */
public final class RollLayout {
  private RollLayout() { }

  /**
   * One kind of row and how many times in a row it is printed.
   *
   * @param entries for each column (left to right) the index of the {@link PrintJob} entry printed there, or -1 for a blank label
   * @param repeat how many identical rows follow one another (at least 1)
   */
  public record Row(List<Integer> entries, int repeat) {}

  /** Width of one printed row in millimetres: the left margin, the labels and the gaps between them. */
  public static double rowWidthMm(LabelTemplate t) {
    return t.marginLeftMm() + t.columns() * t.widthMm() + (t.columns() - 1) * t.gapXMm();
  }

  /** Left edge in millimetres of the label in column {@code column} (0-based) from the left edge of the roll. */
  public static double columnXMm(LabelTemplate t, int column) { return t.marginLeftMm() + column * (t.widthMm() + t.gapXMm()); }

  /** How many rows of the roll {@code total} labels use. */
  public static int rowCount(LabelTemplate t, int total) { return (total + t.columns() - 1) / t.columns(); }

  /** The rows of the job in print order, identical neighbouring rows merged into one with a repeat count. */
  public static List<Row> rows(PrintJob job) {
    int columns = job.template().columns();
    List<Row> out = new ArrayList<>();
    Integer[] row = new Integer[columns];
    int filled = 0;
    for (int i = 0; i < job.entries().size(); i++) {
      for (int c = 0; c < job.entries().get(i).copies(); c++) {
        row[filled++] = i;
        if (filled == columns) {
          add(out, Arrays.asList(row.clone()));
          filled = 0;
        }
      }
    }
    if (filled > 0) {
      for (int c = filled; c < columns; c++) row[c] = -1;
      add(out, Arrays.asList(row.clone()));
    }
    return out;
  }

  private static void add(List<Row> out, List<Integer> entries) {
    int last = out.size() - 1;
    if (last >= 0 && out.get(last).entries().equals(entries)) {
      out.set(last, new Row(entries, out.get(last).repeat() + 1));
    } else {
      out.add(new Row(List.copyOf(entries), 1));
    }
  }
}
