package com.vijay.mall.gst.app;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.gst.domain.GstRow;
import com.vijay.mall.gst.infra.GstRepository;
import com.vijay.mall.pos.app.PosCatalogService;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

/**
 * Bringing a government rate change into the shop in two steps.
 * <ol>
 *   <li>Import: the owner uploads the master as CSV (the official format, the same columns as the seed). A preview lists the rows that are new, the
 *   rows whose rate, cess, tax type or start date changed, and the lines that could not be read; nothing is stored until the owner applies it. One
 *   row is one HSN code under one condition (matched on code + condition).</li>
 *   <li>Update products: products keep the rate saved on them, so after an import the owner sees which products' rate differs from the master and
 *   applies the new rate to the ones chosen.</li>
 * </ol>
 */
@Service
public class GstImportService {
  /** Largest file accepted, in bytes. */
  static final int MAX_BYTES = 3 * 1024 * 1024;
  /** Most data lines in one file. */
  static final int MAX_ROWS = 10_000;
  private static final List<String> REQUIRED = List.of("hsn_code", "condition_key", "igst_rate", "tax_type");

  /** One new or changed row of an import. {@code oldGstPercent} and {@code oldCessRate} are null for a new row. */
  @Schema(name = "GstImportRow")
  public record ImportRow(String hsn, String condition, String description, BigDecimal oldGstPercent, BigDecimal newGstPercent, BigDecimal oldCessRate,
                          BigDecimal newCessRate, LocalDate effectiveFrom) {}

  /** A line that could not be read (line 1 is the header). */
  @Schema(name = "GstImportError")
  public record LineError(int line, String message) {}

  /** The result of an import: what is (or, with apply, was) added and changed. */
  @Schema(name = "GstImportResult")
  public record ImportResult(int rows, List<ImportRow> added, List<ImportRow> changed, int unchanged, List<LineError> errors, boolean applied) {}

  /** A rate the owner can choose for a product: one master row of its HSN. */
  @Schema(name = "GstProductOption")
  public record Option(String condition, String conditionLabel, BigDecimal gstPercent, BigDecimal cessRate) {}

  /** A product whose saved rate may need the master's. */
  @Schema(name = "GstProductImpact")
  public record Impact(UUID productId, String productName, String hsn, BigDecimal currentGstPercent, List<Option> options) {}

  /** The product list. */
  @Schema(name = "GstProductImpactList")
  public record ImpactList(List<Impact> items) {}

  /** One product and the rate to give it. */
  @Schema(name = "GstApplyItem")
  public record ApplyItem(UUID productId, BigDecimal gstPercent) {}

  private final GstRepository repo;
  private final GstAdminService admin;
  private final PosCatalogService products;
  private final JdbcClient jdbc;

  /** Creates the service. */
  public GstImportService(GstRepository repo, GstAdminService admin, PosCatalogService products, JdbcClient jdbc) {
    this.repo = repo;
    this.admin = admin;
    this.products = products;
    this.jdbc = jdbc;
  }

  private record Parsed(int line, String hsn, String condition, String conditionLabel, String description, BigDecimal gst, BigDecimal cess,
                        String taxType, String notification, LocalDate effectiveFrom, String verification) {}

  /**
   * Reads a master CSV and, when {@code apply} is true and no line has an error, stores the new and changed rows in one transaction.
   * @throws ApiException 400 {@code GST_IMPORT_INVALID} for an empty, too large or unreadable file (missing columns)
   */
  @Transactional
  public ImportResult importCsv(byte[] file, boolean apply, UUID actor) {
    if (file == null || file.length == 0) throw invalid("The file is empty");
    if (file.length > MAX_BYTES) throw invalid("The file is larger than 3 MB");
    List<List<String>> lines = parseCsv(new String(file, StandardCharsets.UTF_8).replace("﻿", ""));
    if (lines.isEmpty()) throw invalid("The file is empty");
    Map<String, Integer> col = new HashMap<>();
    List<String> header = lines.getFirst();
    for (int i = 0; i < header.size(); i++) col.put(header.get(i).strip().toLowerCase(Locale.ROOT), i);
    List<String> missing = REQUIRED.stream().filter(c -> !col.containsKey(c)).toList();
    if (!missing.isEmpty()) throw invalid("Columns missing: " + String.join(", ", missing));
    if (lines.size() - 1 > MAX_ROWS) throw invalid("More than " + MAX_ROWS + " rows");

    List<LineError> errors = new ArrayList<>();
    List<Parsed> parsed = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (int i = 1; i < lines.size(); i++) {
      List<String> r = lines.get(i);
      if (r.stream().allMatch(String::isBlank)) continue;
      int line = i + 1;
      try {
        String hsn = cell(r, col, "hsn_code").replaceAll("\\s", "");
        if (!hsn.matches("\\d{4}|\\d{6}|\\d{8}")) throw new IllegalArgumentException("hsn_code must be 4, 6 or 8 digits");
        String cond = cell(r, col, "condition_key").isBlank() ? "ANY" : cell(r, col, "condition_key").strip().toUpperCase(Locale.ROOT);
        BigDecimal gst = number(cell(r, col, "igst_rate"), "igst_rate");
        String cessText = cell(r, col, "cess_rate");
        BigDecimal cess = cessText.isBlank() ? BigDecimal.ZERO : number(cessText, "cess_rate");
        String tax = cell(r, col, "tax_type").strip().toUpperCase(Locale.ROOT);
        if (!List.of("TAXABLE", "NIL", "EXEMPT", "NON_GST").contains(tax)) throw new IllegalArgumentException("tax_type must be TAXABLE, NIL, EXEMPT or NON_GST");
        String eff = cell(r, col, "effective_from").strip();
        LocalDate from = eff.isEmpty() ? null : LocalDate.parse(eff);
        String desc = cell(r, col, "product_description").strip();
        if (desc.isEmpty()) desc = cell(r, col, "tariff_description").strip();
        String ver = cell(r, col, "verification_status").strip().toUpperCase(Locale.ROOT);
        if (!seen.add(hsn + "|" + cond)) throw new IllegalArgumentException("HSN " + hsn + " with condition " + cond + " appears twice in the file");
        parsed.add(new Parsed(line, hsn, cond, cell(r, col, "condition_label").strip(), desc, gst, cess, tax, cell(r, col, "notification_reference").strip(),
            from, ver.isEmpty() ? null : ver));
      } catch (RuntimeException e) {
        errors.add(new LineError(line, e instanceof java.time.format.DateTimeParseException ? "effective_from must be yyyy-MM-dd" : e.getMessage()));
      }
    }

    Map<String, GstRow.Hsn> existing = new HashMap<>();
    for (GstRow.Hsn h : repo.allHsn()) {
      String key = h.hsn() + "|" + h.conditionKey().toUpperCase(Locale.ROOT);
      GstRow.Hsn prev = existing.get(key);
      if (prev == null || (h.active() && !prev.active())) existing.put(key, h);
    }
    List<ImportRow> added = new ArrayList<>();
    List<ImportRow> changed = new ArrayList<>();
    List<Runnable> writes = new ArrayList<>();
    int unchanged = 0;
    for (Parsed p : parsed) {
      GstRow.Hsn old = existing.get(p.hsn() + "|" + p.condition());
      GstRowInput in = new GstRowInput(p.hsn(), p.description().isEmpty() && old != null ? old.productDescription() : p.description(), null, p.gst(), p.cess(),
          p.taxType(), p.condition(), p.conditionLabel().isEmpty() ? null : p.conditionLabel(), p.verification(), p.notification().isEmpty() ? null : p.notification(),
          p.effectiveFrom(), null, List.of());
      if (old == null) {
        if (p.description().isEmpty()) {
          errors.add(new LineError(p.line(), "product_description is needed for a new HSN row"));
          continue;
        }
        added.add(new ImportRow(p.hsn(), p.condition(), p.description(), null, p.gst(), null, p.cess(), p.effectiveFrom()));
        writes.add(() -> admin.createRow(in, actor));
      } else if (old.gstPercent().compareTo(p.gst()) != 0 || zero(old.cessPercent()).compareTo(p.cess()) != 0 || !old.taxType().equals(p.taxType())
          || (p.effectiveFrom() != null && !p.effectiveFrom().equals(old.effectiveFrom())) || !old.active()) {
        changed.add(new ImportRow(p.hsn(), p.condition(), old.productDescription(), old.gstPercent(), p.gst(), zero(old.cessPercent()), p.cess(),
            p.effectiveFrom() == null ? old.effectiveFrom() : p.effectiveFrom()));
        UUID id = old.id();
        writes.add(() -> admin.updateRow(id, in, actor));
      } else {
        unchanged++;
      }
    }
    boolean doApply = apply && errors.isEmpty() && !writes.isEmpty();
    if (doApply) {
      try {
        writes.forEach(Runnable::run);
      } catch (ApiException e) {
        TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        throw invalid("Nothing was saved: " + e.getMessage());
      }
      admin.reloadAfterCommit();
    }
    return new ImportResult(parsed.size(), added, changed, unchanged, errors, doApply);
  }

  /**
   * Products whose saved rate may need the master's: with {@code hsnCodes}, every product under those codes; without, every product whose rate is
   * none of its HSN's master rates. A product's HSN matches the longest master code it starts with (an 8-digit 04012000 matches 0401).
   */
  @Transactional(readOnly = true)
  public ImpactList productImpact(List<String> hsnCodes) {
    Map<String, List<GstRow.Hsn>> byCode = new HashMap<>();
    for (GstRow.Hsn h : repo.allHsn()) if (h.active()) byCode.computeIfAbsent(h.hsn(), k -> new ArrayList<>()).add(h);
    Set<String> wanted = hsnCodes == null ? Set.of() : new LinkedHashSet<>(hsnCodes.stream().map(String::strip).filter(s -> !s.isEmpty()).toList());
    List<Impact> out = new ArrayList<>();
    jdbc.sql("select p.id, p.name_en, pp.hsn, pp.gst_percent from product_pos pp join product p on p.id = pp.product_id where pp.hsn <> '' order by p.name_en, p.id")
        .query((rs, i) -> {
          String hsn = rs.getString("hsn").replaceAll("\\s", "");
          List<GstRow.Hsn> rows = match(byCode, hsn);
          if (rows.isEmpty()) return null;
          BigDecimal current = rs.getBigDecimal("gst_percent");
          boolean pick = wanted.isEmpty()
              ? rows.stream().noneMatch(r -> r.gstPercent().compareTo(current) == 0)
              : wanted.stream().anyMatch(w -> hsn.startsWith(w) || w.startsWith(rows.getFirst().hsn()));
          if (pick) {
            out.add(new Impact(rs.getObject("id", UUID.class), rs.getString("name_en"), hsn, current.stripTrailingZeros(),
                rows.stream().sorted(Comparator.comparing(GstRow.Hsn::conditionKey))
                    .map(r -> new Option(r.conditionKey(), r.conditionLabel(), r.gstPercent().stripTrailingZeros(), zero(r.cessPercent()).stripTrailingZeros())).toList()));
          }
          return null;
        }).list();
    return new ImpactList(out);
  }

  /**
   * Gives each listed product its new rate (other saved details stay). All or nothing.
   * @return how many products changed
   * @throws ApiException 400 for an empty list, more than 2000 items, or a rate the till does not accept; 404 for an unknown product
   */
  @Transactional
  public int applyToProducts(List<ApplyItem> items, UUID actor) {
    if (items == null || items.isEmpty() || items.size() > 2000) throw ApiException.validation("items", "give 1 to 2000 products");
    int n = 0;
    for (ApplyItem it : items) {
      if (it == null || it.productId() == null || it.gstPercent() == null) throw ApiException.validation("items", "every item needs productId and gstPercent");
      if (products.applyGstRate(it.productId(), it.gstPercent(), actor)) n++;
    }
    return n;
  }

  private static List<GstRow.Hsn> match(Map<String, List<GstRow.Hsn>> byCode, String hsn) {
    for (int len = Math.min(8, hsn.length()); len >= 4; len -= 2) {
      List<GstRow.Hsn> rows = byCode.get(hsn.substring(0, len));
      if (rows != null) return rows;
    }
    return List.of();
  }

  private static BigDecimal zero(BigDecimal v) { return v == null ? BigDecimal.ZERO : v; }

  private static ApiException invalid(String message) { return ApiException.unprocessable("GST_IMPORT_INVALID", message, Map.of()); }

  private static String cell(List<String> r, Map<String, Integer> col, String name) {
    Integer i = col.get(name);
    return i == null || i >= r.size() ? "" : r.get(i);
  }

  private static BigDecimal number(String s, String field) {
    try {
      BigDecimal v = new BigDecimal(s.strip());
      if (v.signum() < 0 || v.compareTo(BigDecimal.valueOf(100)) > 0) throw new IllegalArgumentException(field + " must be 0 to 100");
      return v;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(field + " must be a number");
    }
  }

  /** RFC 4180 CSV: commas, double quotes (a doubled quote inside is a quote), CRLF or LF line ends. */
  static List<List<String>> parseCsv(String text) {
    List<List<String>> rows = new ArrayList<>();
    List<String> row = new ArrayList<>();
    StringBuilder f = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quoted) {
        if (c == '"') {
          if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
            f.append('"');
            i++;
          } else {
            quoted = false;
          }
        } else {
          f.append(c);
        }
      } else if (c == '"') {
        quoted = true;
      } else if (c == ',') {
        row.add(f.toString());
        f.setLength(0);
      } else if (c == '\n' || c == '\r') {
        if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
        row.add(f.toString());
        f.setLength(0);
        rows.add(row);
        row = new ArrayList<>();
      } else {
        f.append(c);
      }
    }
    if (f.length() > 0 || !row.isEmpty()) {
      row.add(f.toString());
      rows.add(row);
    }
    return rows;
  }
}
