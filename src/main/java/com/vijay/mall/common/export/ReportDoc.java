package com.vijay.mall.common.export;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A report as it is downloaded: a title, the shop and the period, then blocks of summary figures, tables (with a total row) and notes.
 * Every report fills one of these and {@link ReportExports} writes it as PDF or Excel, so both files show the same thing as the screen.
 *
 * @param title what the report is, such as "Day book (rojmel)"
 * @param shopName the shop, printed on every page
 * @param period the dates covered, such as "18-12-2026" or "01-12-2026 to 18-12-2026"; empty when the report has no period
 */
public record ReportDoc(String title, String shopName, String period, List<Block> blocks) {

  /** A part of the report. */
  public sealed interface Block permits Facts, Table, Note {}

  /** Summary figures in label / value pairs, such as "Cash received: Rs 1,200". */
  public record Facts(String title, List<Fact> facts) implements Block {}

  /** One summary figure; {@code value} is a {@link Money}, a number or text. */
  public record Fact(String label, Object value) {}

  /**
   * A table. A cell is text, a number, a {@link Money} or null (blank); {@code total} is the bold last row, or null.
   *
   * @param title shown above the table; may be empty
   */
  public record Table(String title, List<Col> cols, List<List<Object>> rows, List<Object> total) implements Block {}

  /** A column; {@code right} for amounts and numbers. */
  public record Col(String name, boolean right) {}

  /** A line of plain text, such as how a figure is worked out. */
  public record Note(String text) implements Block {}

  /** An amount in paise: Excel gets the number of rupees, the PDF "Rs 1,234.50". */
  public record Money(long paise) {}

  /** A money cell; null stays blank. */
  public static Money money(Long paise) { return paise == null ? null : new Money(paise); }

  /** A money cell. */
  public static Money money(long paise) { return new Money(paise); }

  /** A text column. */
  public static Col text(String name) { return new Col(name, false); }

  /** An amount or number column. */
  public static Col num(String name) { return new Col(name, true); }

  /** A row of cells. */
  public static List<Object> row(Object... cells) { return new ArrayList<>(Arrays.asList(cells)); }

  /** Builds a report block by block. */
  public static Builder builder(String title, String shopName, String period) { return new Builder(title, shopName, period); }

  /** Collects the blocks of a report. */
  public static final class Builder {
    private final String title, shopName, period;
    private final List<Block> blocks = new ArrayList<>();

    private Builder(String title, String shopName, String period) {
      this.title = title;
      this.shopName = shopName == null ? "" : shopName;
      this.period = period == null ? "" : period;
    }

    /** Adds summary figures. */
    public Builder facts(String title, List<Fact> facts) {
      if (!facts.isEmpty()) blocks.add(new Facts(title, List.copyOf(facts)));
      return this;
    }

    /** Adds a table. */
    public Builder table(String title, List<Col> cols, List<List<Object>> rows, List<Object> total) {
      blocks.add(new Table(title == null ? "" : title, List.copyOf(cols), rows, total));
      return this;
    }

    /** Adds a note. */
    public Builder note(String text) {
      if (text != null && !text.isBlank()) blocks.add(new Note(text));
      return this;
    }

    /** The report. */
    public ReportDoc build() { return new ReportDoc(title, shopName, period, List.copyOf(blocks)); }
  }
}
