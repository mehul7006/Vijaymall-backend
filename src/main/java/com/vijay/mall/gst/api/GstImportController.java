package com.vijay.mall.gst.api;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.gst.app.GstImportService;
import com.vijay.mall.gst.app.GstImportService.ApplyItem;
import com.vijay.mall.gst.app.GstImportService.ImpactList;
import com.vijay.mall.gst.app.GstImportService.ImportResult;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Admin only (under /admin): bringing a government GST rate change in. Upload the master CSV to preview it ({@code apply=false}), upload it again
 * with {@code apply=true} to store it, then update the products whose saved rate differs.
 */
@RestController
@RequestMapping("/api/v1/admin/gst-master")
public class GstImportController {
  /** Request body of the product update. */
  @Schema(name = "GstApplyBody")
  public record ApplyBody(List<ApplyItem> items) {}

  /** How many products changed. */
  @Schema(name = "GstApplyResult")
  public record ApplyResult(int updated) {}

  private final GstImportService imports;

  /** Creates the controller. */
  public GstImportController(GstImportService imports) { this.imports = imports; }

  /**
   * Reads the master CSV (multipart field {@code file}, the official column names). {@code apply=false} (default) only previews; {@code apply=true}
   * stores the new and changed rows, all or nothing, and only when no line has an error. 422 {@code GST_IMPORT_INVALID} for an unreadable file.
   */
  @PostMapping(value = "/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ImportResult importCsv(@RequestPart("file") MultipartFile file, @RequestParam(defaultValue = "false") boolean apply) {
    try {
      return imports.importCsv(file.getBytes(), apply, CurrentUser.id());
    } catch (IOException e) {
      throw ApiException.unprocessable("GST_IMPORT_INVALID", "The file could not be read", java.util.Map.of());
    }
  }

  /**
   * Products whose saved rate may need the master's. {@code hsn} is a comma list of codes (every product under them); left out, every product whose
   * rate is none of its HSN's master rates.
   */
  @GetMapping("/product-impact")
  public ImpactList productImpact(@RequestParam(required = false) String hsn) {
    return imports.productImpact(hsn == null || hsn.isBlank() ? null : Arrays.asList(hsn.split(",")));
  }

  /** Gives each listed product its new rate, all or nothing. */
  @PostMapping("/apply-to-products")
  public ApplyResult apply(@RequestBody ApplyBody b) { return new ApplyResult(imports.applyToProducts(b == null ? null : b.items(), CurrentUser.id())); }
}
