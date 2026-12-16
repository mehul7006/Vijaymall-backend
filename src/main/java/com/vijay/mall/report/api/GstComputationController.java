package com.vijay.mall.report.api;

import com.vijay.mall.report.app.GstComputationService;
import java.time.YearMonth;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The monthly GST computation for the CA: on screen, as an Excel file, and by e-mail. {@code month} is like 2026-11; blank = last month. */
@RestController
@RequestMapping("/api/v1/admin/reports/gst-computation")
public class GstComputationController {
  private final GstComputationService gst;

  /** Creates the controller. */
  public GstComputationController(GstComputationService gst) { this.gst = gst; }

  /** The month's figures, plus the CA's address and whether the monthly e-mail is on. */
  @GetMapping
  public Map<String, Object> view(@RequestParam(required = false) String month) {
    YearMonth m = gst.month(month);
    return Map.of("month", m.toString(), "computation", gst.compute(m), "caEmail", gst.caEmail(), "autoSend", gst.autoSend());
  }

  /** The month as an Excel file (.xlsx) laid out like the usual GST Computation Summary. */
  @GetMapping("/excel")
  public ResponseEntity<byte[]> excel(@RequestParam(required = false) String month) {
    YearMonth m = gst.month(month);
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + GstComputationService.fileName(m) + "\"")
        .contentType(MediaType.parseMediaType(GstComputationService.XLSX))
        .body(gst.excel(m));
  }

  /** E-mails the month's Excel file to the CA now. 400 CA_EMAIL_MISSING, 503 GST_MAIL_FAILED. */
  @PostMapping("/send")
  public Map<String, String> send(@RequestParam(required = false) String month) {
    YearMonth m = gst.month(month);
    return Map.of("month", m.toString(), "sentTo", gst.send(m));
  }
}
