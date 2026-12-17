package com.vijay.mall.report.api;

import com.vijay.mall.report.app.ExpiryReportService;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin: stock on the shelf by expiry day, for a range of days (sold stock is not listed). */
@RestController
public class ExpiryReportController {
  private final ExpiryReportService reports;

  /** Creates the controller. */
  public ExpiryReportController(ExpiryReportService reports) { this.reports = reports; }

  /** Lots with stock expiring from {@code from} to {@code to} (shop dates, both included; default today to 30 days on), day by day. */
  @GetMapping("/api/v1/admin/reports/expiry")
  public ExpiryReportService.ExpiryReport report(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    return reports.report(from, to);
  }
}
