package com.vijay.mall.report.api;

import com.vijay.mall.report.app.FinancialStatementService;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin: profit and loss account, cost check and balance sheet (default: this financial year up to today). */
@RestController
@RequestMapping("/api/v1/admin/reports/financials")
public class FinancialStatementController {
  private final FinancialStatementService fin;

  /** Creates the controller. */
  public FinancialStatementController(FinancialStatementService fin) { this.fin = fin; }

  /** The statements for {@code from}..{@code to} (both included); the balance sheet is as on {@code to}. */
  @GetMapping
  public FinancialStatementService.FinancialReport view(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    return fin.report(from, to);
  }

  /** The same as an Excel file. */
  @GetMapping("/excel")
  public ResponseEntity<byte[]> excel(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    var r = fin.report(from, to);
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + FinancialStatementService.fileName(r.from(), r.to()) + "\"")
        .contentType(MediaType.parseMediaType(FinancialStatementService.XLSX)).body(fin.excel(r));
  }

  /** E-mails the Excel file to the CA. 400 CA_EMAIL_MISSING, 503 FINANCIALS_MAIL_FAILED. */
  @PostMapping("/send")
  public Map<String, String> send(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    return Map.of("sentTo", fin.send(from, to));
  }
}
