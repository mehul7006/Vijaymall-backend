package com.vijay.mall.report.api;

import com.vijay.mall.common.export.ReportExports;
import com.vijay.mall.report.app.DayBookService;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin: the day book (rojmel), cash and bank money in and out of a period (default today). */
@RestController
@RequestMapping("/api/v1/admin/reports/day-book")
public class DayBookController {
  private final DayBookService book;

  /** Creates the controller. */
  public DayBookController(DayBookService book) { this.book = book; }

  /** The day book of {@code from}..{@code to}, both days included; one day when only one is given. */
  @GetMapping
  public DayBookService.DayBook view(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                     @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    return book.report(from, to);
  }

  /** The same as a PDF ({@code format=pdf}) or Excel ({@code format=xlsx}) file. */
  @GetMapping("/export")
  public ResponseEntity<byte[]> export(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                       @RequestParam(defaultValue = "pdf") String format) {
    var d = book.report(from, to);
    return ReportExports.download(book.document(d), format, DayBookService.baseName(d.from(), d.to()));
  }

  /** The same as an Excel file. */
  @GetMapping("/excel")
  public ResponseEntity<byte[]> excel(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    var d = book.report(from, to);
    return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + DayBookService.fileName(d.from(), d.to()) + "\"")
        .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")).body(book.excel(d));
  }
}
