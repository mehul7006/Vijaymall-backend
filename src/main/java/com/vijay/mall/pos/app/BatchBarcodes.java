package com.vijay.mall.pos.app;

import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.pos.infra.PosCatalogRepository;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Barcodes made per batch, when the admin chooses "Barcode per batch" ({@code barcode.labelCode = BATCH}). The code joins the parts the
 * admin picked ({@code barcode.labelCodeParts}) with "-": product code (item code, else the product's own barcode), variant, batch, expiry
 * (yyMMdd), packed on (yyMMdd) and MRP in rupees, for example {@code 1629-250G-VSM2027}. It is printed as Code 128. The same batch gives
 * the same code again. A scan looks here first and then at the product's own barcodes, so labels printed earlier keep scanning.
 */
@Component
public class BatchBarcodes {
  /** The parts a code can carry, in the order the admin lists them. */
  public enum Part { PRODUCT, VARIANT, BATCH, EXPIRY, PACKED, MRP }

  /** The default parts: product code, variant and batch. */
  public static final List<Part> DEFAULT_PARTS = List.of(Part.PRODUCT, Part.VARIANT, Part.BATCH);

  /** What a batch code stands for. */
  public record Hit(UUID productId, String batchNo, LocalDate expiryDate) {}

  /** The batch details a code is made from; any may be null. */
  public record Source(String productCode, String variant, String batchNo, LocalDate expiry, LocalDate packedOn, long mrpPaise) {}

  private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("yyMMdd");
  static final int MAX_LENGTH = 40;

  private final JdbcClient jdbc;
  private final RuntimeSettings settings;
  private final PosCatalogRepository barcodes;

  /** Creates the component. */
  public BatchBarcodes(JdbcClient jdbc, RuntimeSettings settings, PosCatalogRepository barcodes) {
    this.jdbc = jdbc;
    this.settings = settings;
    this.barcodes = barcodes;
  }

  /** True when labels get a barcode per batch. */
  public boolean enabled() { return "BATCH".equalsIgnoreCase(settings.get(Settings.BARCODE_LABEL_CODE).strip()); }

  /** The parts picked by the admin; unknown words are skipped, nothing valid gives the default. */
  public List<Part> parts() { return parseParts(settings.get(Settings.BARCODE_LABEL_CODE_PARTS)); }

  static List<Part> parseParts(String text) {
    Set<Part> out = new LinkedHashSet<>();
    for (String w : (text == null ? "" : text).split("[,; ]+")) {
      try {
        if (!w.isBlank()) out.add(Part.valueOf(w.strip().toUpperCase(Locale.ROOT)));
      } catch (IllegalArgumentException ignored) {
        // not a part
      }
    }
    return out.isEmpty() ? DEFAULT_PARTS : List.copyOf(out);
  }

  /** The code text for these details (before making it unique); empty parts are left out. */
  static String compose(List<Part> parts, Source s) {
    List<String> bits = new ArrayList<>();
    for (Part p : parts) {
      String v = switch (p) {
        case PRODUCT -> clean(s.productCode(), 14);
        case VARIANT -> clean(s.variant(), 8);
        case BATCH -> clean(s.batchNo(), 14);
        case EXPIRY -> s.expiry() == null ? "" : s.expiry().format(YMD);
        case PACKED -> s.packedOn() == null ? "" : s.packedOn().format(YMD);
        case MRP -> s.mrpPaise() <= 0 ? "" : Long.toString(s.mrpPaise() / 100);
      };
      if (!v.isEmpty()) bits.add(v);
    }
    String code = String.join("-", bits);
    return code.length() > MAX_LENGTH ? code.substring(0, MAX_LENGTH) : code;
  }

  /** Capital letters and digits only (Code 128 and every scanner read them the same way). */
  static String clean(String s, int max) {
    if (s == null) return "";
    String c = s.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    return c.length() > max ? c.substring(0, max) : c;
  }

  /**
   * The batch code of a product for these details, saved so a scan finds it. Empty when there is nothing batch-specific to print
   * (no batch, expiry or packing date among the picked parts), so the label keeps the product's own barcode.
   */
  @Transactional
  public Optional<String> codeFor(UUID productId, Source s) {
    List<Part> parts = parts();
    boolean batchSpecific = parts.contains(Part.BATCH) && !clean(s.batchNo(), 14).isEmpty()
        || parts.contains(Part.EXPIRY) && s.expiry() != null || parts.contains(Part.PACKED) && s.packedOn() != null;
    if (!batchSpecific) return Optional.empty();
    String base = compose(parts, s);
    if (base.isEmpty()) return Optional.empty();
    for (int n = 1; n < 100; n++) {
      String code = n == 1 ? base : base + "-" + n;
      Optional<UUID> owner = barcodes.productByBarcode(code);
      if (owner.isPresent() && !owner.get().equals(productId)) continue;
      jdbc.sql("""
              insert into batch_barcode (code, product_id, batch_no, expiry_date, packed_on, mrp_paise, created_at)
              values (:c, :p, :b, :e, :k, :m, now()) on conflict (code) do nothing""")
          .param("c", code).param("p", productId).param("b", s.batchNo()).param("e", s.expiry()).param("k", s.packedOn())
          .param("m", s.mrpPaise()).update();
      UUID saved = jdbc.sql("select product_id from batch_barcode where code = :c").param("c", code).query(UUID.class).single();
      if (saved.equals(productId)) return Optional.of(code);
    }
    return Optional.empty();
  }

  /** The product and batch of a scanned batch code; letters are matched in capitals. */
  public Optional<Hit> find(String code) {
    if (code == null || code.isBlank()) return Optional.empty();
    return jdbc.sql("select product_id, batch_no, expiry_date from batch_barcode where code = :c")
        .param("c", code.strip().toUpperCase(Locale.ROOT))
        .query((r, _) -> new Hit(r.getObject("product_id", UUID.class), r.getString("batch_no"), r.getObject("expiry_date", LocalDate.class)))
        .optional();
  }
}
