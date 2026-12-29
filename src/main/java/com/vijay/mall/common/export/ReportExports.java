package com.vijay.mall.common.export;

import com.vijay.mall.common.error.ApiException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Sends a {@link ReportDoc} as a downloaded PDF or Excel file: {@code format} is {@code pdf} or {@code xlsx} (also {@code excel}). */
public final class ReportExports {
  /** The Excel content type. */
  public static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd-MM-yyyy");

  private ReportExports() {}

  /** The PDF file. */
  public static byte[] pdf(ReportDoc doc) { return ReportPdf.render(doc); }

  /** The Excel file. */
  public static byte[] xlsx(ReportDoc doc) { return ReportXlsx.render(doc); }

  /**
   * The download response; the file is named {@code baseName} plus .pdf or .xlsx.
   *
   * @throws ApiException 400 for another format
   */
  public static ResponseEntity<byte[]> download(ReportDoc doc, String format, String baseName) {
    String f = format == null ? "pdf" : format.strip().toLowerCase(Locale.ROOT);
    boolean pdf = switch (f) {
      case "pdf" -> true;
      case "xlsx", "excel" -> false;
      default -> throw ApiException.validation("format", "pdf or xlsx");
    };
    String name = baseName.replaceAll("[^A-Za-z0-9_.-]+", "_") + (pdf ? ".pdf" : ".xlsx");
    return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + "\"")
        .contentType(MediaType.parseMediaType(pdf ? MediaType.APPLICATION_PDF_VALUE : XLSX)).body(pdf ? pdf(doc) : xlsx(doc));
  }

  /** "18-12-2026", or "01-12-2026 to 18-12-2026" for more than one day. */
  public static String period(LocalDate from, LocalDate to) {
    if (from == null && to == null) return "";
    if (from == null) return "Up to " + DAY.format(to);
    if (to == null || from.equals(to)) return DAY.format(from);
    return DAY.format(from) + " to " + DAY.format(to);
  }

  /** dd-MM-yyyy. */
  public static String day(LocalDate d) { return d == null ? "" : DAY.format(d); }

  /** An amount of zero or more as rupees with Indian commas, such as 1,20,000.50, for a cell that also holds words. */
  public static String rupees(long paise) { return ReportPdf.group(paise / 100) + String.format(java.util.Locale.ROOT, ".%02d", paise % 100); }
}
