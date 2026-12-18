package com.vijay.mall.label.domain;

import java.util.UUID;

/**
 * A saved label layout.
 *
 * <p>For a THERMAL template the size is the label itself and the grid fields are 1, 1, 0, 0, 0, 0. For a SHEET template the size is
 * one label cell and the grid places {@code columns x rows} cells on an A4 page: the first cell starts {@code marginLeftMm} from the
 * left edge and {@code marginTopMm} from the top, and cells are {@code gapXMm} / {@code gapYMm} apart.
 *
 * @param builtIn true for the sizes that come with the system: they can be changed and reset to their defaults, not deleted
 * @param customized true for a built-in size whose settings differ from the ones it came with
 */
public record LabelTemplate(UUID id, String name, Kind kind, double widthMm, double heightMm, int columns, int rows,
                            double gapXMm, double gapYMm, double marginLeftMm, double marginTopMm, BarcodeType barcodeType,
                            LabelFields fields, boolean builtIn, boolean customized) {
  /** A template as it is (not marked as changed from a default). */
  public LabelTemplate(UUID id, String name, Kind kind, double widthMm, double heightMm, int columns, int rows, double gapXMm, double gapYMm,
                       double marginLeftMm, double marginTopMm, BarcodeType barcodeType, LabelFields fields, boolean builtIn) {
    this(id, name, kind, widthMm, heightMm, columns, rows, gapXMm, gapYMm, marginLeftMm, marginTopMm, barcodeType, fields, builtIn, false);
  }

  /** True when the two print the same: size, grid, gaps, margins, barcode and fields (not the id, name or flags). */
  public boolean sameSettings(LabelTemplate o) {
    return kind == o.kind && widthMm == o.widthMm && heightMm == o.heightMm && columns == o.columns && rows == o.rows && gapXMm == o.gapXMm
        && gapYMm == o.gapYMm && marginLeftMm == o.marginLeftMm && marginTopMm == o.marginTopMm && barcodeType == o.barcodeType
        && fields.equals(o.fields);
  }

  /** The same template printing another kind of barcode. */
  public LabelTemplate withBarcodeType(BarcodeType type) {
    return new LabelTemplate(id, name, kind, widthMm, heightMm, columns, rows, gapXMm, gapYMm, marginLeftMm, marginTopMm, type, fields, builtIn, customized);
  }

  /** A4 page size in millimetres, the page of every SHEET template. */
  public static final double A4_WIDTH_MM = 210;
  /** A4 page height in millimetres. */
  public static final double A4_HEIGHT_MM = 297;

  /** The kind of media the template is for. */
  public enum Kind { THERMAL, SHEET }

  /** The barcode symbology printed on the label. */
  public enum BarcodeType { EAN13, CODE128, QR }

  /** How many labels one page of the template holds. */
  public int perPage() { return columns * rows; }

  /** A copy with another id, name and the built-in flag off, used when a template is created from a request. */
  public LabelTemplate withIdentity(UUID newId, String newName, boolean isBuiltIn) {
    return new LabelTemplate(newId, newName, kind, widthMm, heightMm, columns, rows, gapXMm, gapYMm, marginLeftMm, marginTopMm,
        barcodeType, fields, isBuiltIn);
  }
}
