package com.vijay.mall.pos.app;

import java.math.BigDecimal;
import com.vijay.mall.common.tax.GstRates;
import com.vijay.mall.common.tax.ProductGst;
import com.vijay.mall.catalog.app.CatalogService;
import com.vijay.mall.catalog.domain.AdminProduct;
import com.vijay.mall.catalog.domain.ProductData;
import com.vijay.mall.common.Page;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.gst.app.GstService;
import com.vijay.mall.inventory.app.InventoryService;
import com.vijay.mall.inventory.domain.Lot;
import com.vijay.mall.inventory.domain.LotInfo;
import com.vijay.mall.pos.app.PosViews.PosAttributes;
import com.vijay.mall.pos.app.PosViews.PosProduct;
import com.vijay.mall.pos.app.PosViews.Scan;
import com.vijay.mall.pos.domain.BarcodeParser;
import com.vijay.mall.pos.domain.DisplayNames;
import com.vijay.mall.pos.domain.Gtin;
import com.vijay.mall.pos.domain.PosRecords.ProductPos;
import com.vijay.mall.pos.domain.PosRecords.ShopSetting;
import com.vijay.mall.pos.domain.ScannedCode;
import com.vijay.mall.pos.domain.SoldBy;
import com.vijay.mall.pos.domain.VariableMeasureBarcode;
import com.vijay.mall.pos.domain.WeighedMode;
import com.vijay.mall.pos.infra.PosCatalogRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Finds products at the counter (scan or search) and keeps their counter attributes and barcodes. */
@Service
public class PosCatalogService {
  private final CatalogService catalog;
  private final PosCatalogRepository repo;
  private final ShopService shop;
  private final InventoryService inventory;
  private final AuditService audit;
  private final Clock clock;

  /** Creates the service. */
  public PosCatalogService(CatalogService catalog, PosCatalogRepository repo, ShopService shop, InventoryService inventory,
                           AuditService audit, Clock clock) {
    this.catalog = catalog;
    this.repo = repo;
    this.shop = shop;
    this.inventory = inventory;
    this.audit = audit;
    this.clock = clock;
  }

  private VariableMeasureBarcode variableMeasure;
  private GstService gst;

  /** Optional (plain unit tests run without it): the GST master, which fills a blank rate or HSN of a product never configured. */
  @Autowired(required = false)
  void setGst(GstService gst) { this.gst = gst; }

  private BatchBarcodes batchCodes;

  /** Optional (plain unit tests run without it): barcodes made per batch, looked up before the product's own barcodes. */
  @Autowired(required = false)
  void setBatchBarcodes(BatchBarcodes batchCodes) { this.batchCodes = batchCodes; }

  /** Optional (plain unit tests run without it): the weighing-scale barcode reader, which only reads when its setting is on. */
  @Autowired(required = false)
  void setVariableMeasure(VariableMeasureBarcode variableMeasure) { this.variableMeasure = variableMeasure; }

  // ---------- counter ----------
  /** Resolves a scanned code. Unknown codes and inactive products are 404 so the cashier can search by name instead. */
  public Scan scan(String raw) {
    ShopSetting s = shop.get();
    ScannedCode code = decode(raw, s);
    return switch (code) {
      case ScannedCode.Plain p -> {
        UUID id = productOf(p.code()).orElseThrow(() -> ApiException.notFound("Barcode"));
        PosProduct product = one(id);
        if (product.soldBy() == SoldBy.WEIGHT) throw ApiException.validation("code", "weighed item: enter the weight");
        PosViews.PosBatchScan batch = batchOf(p.code(), id, product);
        long unit = batch == null ? product.pricePaise() : batch.pricePaise();
        yield new Scan(product, 1, product.soldBy().lineAmount(unit, 1),
            inventory.lotInfo(id, product.pricePaise(), product.mrpPaise()).orElse(null), batch);
      }
      case ScannedCode.Weighed w -> {
        ProductPos pos = repo.findByPlu(normalizePlu(w.plu())).orElseThrow(() -> ApiException.notFound("Item code"));
        PosProduct product = one(pos.productId());
        if (product.soldBy() != SoldBy.WEIGHT) throw ApiException.validation("code", "this item code is not a weighed item");
        long grams = w.mode() == WeighedMode.WEIGHT_GRAMS ? w.value() : product.soldBy().qtyForAmount(product.pricePaise(), w.value());
        if (grams <= 0 || grams > 100_000) throw ApiException.validation("code", "weight on the label is out of range");
        yield new Scan(product, (int) grams, product.soldBy().lineAmount(product.pricePaise(), (int) grams),
            inventory.lotInfo(pos.productId(), product.pricePaise(), product.mrpPaise()).orElse(null));
      }
    };
  }

  /**
   * The batch a scanned batch label stands for, when the item is lot-priced and that batch still has stock; null otherwise (the item is
   * then billed the usual way, oldest stock first).
   */
  private PosViews.PosBatchScan batchOf(String code, UUID productId, PosProduct product) {
    if (batchCodes == null) return null;
    Optional<BatchBarcodes.Hit> hit = batchCodes.find(code);
    if (hit.isEmpty() || !hit.get().productId().equals(productId)) return null;
    String batchNo = hit.get().batchNo() == null ? "" : hit.get().batchNo().strip();
    if (hit.get().lotId() != null) { // the barcode of one lot: always the price on its label, also when the count says it is sold out
      return inventory.lot(hit.get().lotId()).filter(l -> l.productId().equals(productId)).map(l -> l.withPriceIfNone(hit.get().pricePaise(), hit.get().mrpPaise()))
          .map(l -> new PosViews.PosBatchScan(code.strip().toUpperCase(Locale.ROOT), l.batchNo(), l.expiryDate(),
              l.pricePaise() == null ? product.pricePaise() : l.pricePaise(), l.mrpPaise() == null ? product.mrpPaise() : l.mrpPaise(), l.qtyRemaining()))
          .orElse(null);
    }
    var expiry = hit.get().expiryDate();
    if (batchNo.isEmpty() && expiry == null) return null;
    List<Lot> lots = inventory.pricedLots(List.of(productId)).getOrDefault(productId, List.of());
    return lots.stream().filter(l -> l.qtyRemaining() > 0)
        .filter(l -> batchNo.isEmpty() || batchNo.equalsIgnoreCase(l.batchNo() == null ? "" : l.batchNo().strip()))
        .filter(l -> expiry == null || expiry.equals(l.expiryDate()))
        .findFirst()
        .map(l -> new PosViews.PosBatchScan(code.strip().toUpperCase(Locale.ROOT), l.batchNo(), l.expiryDate(),
            l.pricePaise() == null ? product.pricePaise() : l.pricePaise(), l.mrpPaise() == null ? product.mrpPaise() : l.mrpPaise(),
            l.qtyRemaining()))
        .orElse(null);
  }

  /**
   * Reads a scanned string. A code that is a saved barcode is always an ordinary pack code, even when it starts with the scale
   * prefix (store-generated barcodes may). The switched-on variable-measure reader is tried before the shop's weighed prefix.
   */
  private ScannedCode decode(String raw, ShopSetting s) {
    String text = raw == null ? "" : SYMBOLOGY.matcher(raw.strip()).replaceFirst("");
    if (variableMeasure != null && variableMeasure.enabled()) {
      Optional<VariableMeasureBarcode.Reading> reading = variableMeasure.parse(text);
      if (reading.isPresent()) return new ScannedCode.Weighed(reading.get().itemCode(), reading.get().value(), s.weighedMode());
    }
    boolean scaleShaped = !s.weighedPrefix().isEmpty() && text.matches("\\d{13}") && text.startsWith(s.weighedPrefix());
    if (scaleShaped && (repo.productByBarcode(text).isPresent() || batchCodes != null && batchCodes.find(text).isPresent())) {
      return new ScannedCode.Plain(text);
    }
    try {
      return BarcodeParser.parse(text, s.weighedPrefix(), s.weighedMode())
          .orElseThrow(() -> ApiException.validation("code", "code is empty"));
    } catch (IllegalArgumentException e) {
      throw ApiException.validation("code", e.getMessage());
    }
  }

  /**
   * A version stamp for the product list as the counter sees it: the time of the latest change to any product or its counter
   * details. An offline till keeps its own copy and downloads again when this is newer than the stamp it saved.
   */
  public Instant catalogVersion() {
    Instant a = catalog.lastChange();
    Instant b = repo.lastChange();
    if (a == null) return b == null ? Instant.EPOCH : b;
    return b != null && b.isAfter(a) ? b : a;
  }

  /**
   * Searches counter products by name, with price, GST, barcodes and stock on hand.
   *
   * @param page zero-based page number
   * @param size page size
   */
  public Page<PosProduct> search(String q, int page, int size) { return search(q, page, size, null); }

  /**
   * Searches counter products. {@code q} matches names, and also any barcode or the item code (PLU) exactly; a product with
   * an exact barcode or code match is listed first. With {@code updatedSince} only products whose data changed at or after
   * that instant are returned: the product itself, its counter attributes or its barcodes (a removed barcode alone is not
   * seen, because only creation times are kept for barcodes).
   *
   * @param page zero-based page number
   * @param size page size
   * @param updatedSince keep only products changed at or after this instant (null = all)
   */
  public Page<PosProduct> search(String q, int page, int size, Instant updatedSince) {
    if (q != null && q.length() > 100) throw ApiException.validation("q", "must be at most 100 characters");
    Set<UUID> exact = exactMatches(q);
    Page<ProductData> found = exact.isEmpty() && updatedSince == null ? catalog.posSearch(q, page, size)
        : catalog.posSearch(q, exact, updatedSince, page, size);
    return found.withItems(views(found.items()));
  }

  /** The code type some scanners put before the digits, such as {@code ]E0} for EAN-13. */
  private static final Pattern SYMBOLOGY = Pattern.compile("^][A-Za-z][0-9](?=.)");

  /**
   * The product of a scanned code: a batch code made for labels first, then the product's barcodes. Scanners send one and the same barcode in different ways: UPC-A as 12 digits or as EAN-13 with
   * a zero in front, and letters as capitals or not (Caps Lock), so those are tried when the exact code is not known.
   */
  private Optional<UUID> productOf(String code) {
    // the newer batch codes first, then the product's own (older) barcodes
    if (batchCodes != null) {
      Optional<BatchBarcodes.Hit> hit = batchCodes.find(code);
      if (hit.isPresent()) return Optional.of(hit.get().productId());
    }
    Set<String> forms = new LinkedHashSet<>();
    forms.add(code);
    if (code.matches("\\d{12}")) forms.add("0" + code);
    if (code.matches("0\\d{12}")) forms.add(code.substring(1));
    forms.add(code.toUpperCase(Locale.ROOT));
    forms.add(code.toLowerCase(Locale.ROOT));
    return forms.stream().map(repo::productByBarcode).flatMap(Optional::stream).findFirst();
  }

  /** Products that own the typed text as a barcode or as an item code (PLU, leading zeros ignored). */
  private Set<UUID> exactMatches(String q) {
    Set<UUID> ids = new LinkedHashSet<>();
    if (q == null || q.isBlank()) return ids;
    String t = q.strip();
    productOf(t).ifPresent(ids::add);
    if (t.matches("\\d{1,6}")) repo.findByPlu(normalizePlu(t)).map(ProductPos::productId).ifPresent(ids::add);
    return ids;
  }

  private PosProduct one(UUID id) {
    List<ProductData> d = catalog.posProducts(List.of(id)).stream().filter(ProductData::active).toList();
    if (d.isEmpty()) throw ApiException.notFound("Product");
    return views(d).get(0);
  }

  private List<PosProduct> views(Collection<ProductData> items) {
    List<UUID> ids = items.stream().map(ProductData::id).toList();
    Map<UUID, ProductPos> pos = repo.forProducts(ids);
    var stocks = inventory.stocks(ids);
    Map<UUID, String> variants = catalog.posVariantNames(ids);
    Map<UUID, List<Lot>> lotPriced = inventory.pricedLots(ids);
    Map<UUID, List<BatchBarcodes.LotCode>> lotCodes = batchCodes == null ? Map.of() : batchCodes.lotCodes(ids);
    return items.stream().map(p -> {
      ProductPos a = pos.get(p.id());
      String variant = variants.getOrDefault(p.id(), "");
      String pack = p.packSize() == null ? "" : p.packSize();
      return new PosProduct(p.id(), p.nameEn(), p.nameGu(), p.pricePaise(), p.mrpPaise(), a.soldBy(), a.gstPercent(), a.hsn(),
          a.plu(), a.soldBy() == SoldBy.WEIGHT, stocks.get(p.id()).qty(), p.imageUrl(), p.coinRedeemable(), p.earnsCoins(),
          repo.barcodesOf(p.id()), pack, p.unit() == null ? "" : p.unit(), variant, DisplayNames.of(p.nameEn(), variant, pack),
          LotInfo.of(lotPriced.getOrDefault(p.id(), List.of()), true, p.pricePaise(), p.mrpPaise()).orElse(null),
          lotCodes.getOrDefault(p.id(), List.of()));
    }).toList();
  }

  // ---------- admin ----------
  /**
   * The counter attributes of a product (how it is sold, PLU, GST, HSN, barcodes); defaults when none were saved.
   *
   * @throws ApiException 404 if the product does not exist
   */
  public PosAttributes attributes(UUID productId) {
    catalog.adminGet(productId);
    Optional<ProductPos> row = repo.find(productId);
    ProductPos p = row.orElse(ProductPos.defaults(productId));
    return new PosAttributes(productId, p.soldBy(), p.plu(), p.gstPercent(), p.hsn(), p.soldBy() == SoldBy.WEIGHT,
        repo.barcodesOf(productId), row.isPresent() ? "STORED" : "DEFAULT", null);
  }

  /** Where a saved rate and HSN came from; see {@link PosAttributes}. */
  private record Fill(String source, GstService.Defaults master) {}

  /**
   * Saves counter attributes and replaces the barcodes. Weighed items become counter-only.
   *
   * <p>{@code gstPercent} and {@code hsn} are optional and follow one rule: a value the caller sent always wins (a typed 0 is a rate,
   * not blank). A value that is left out, null (or, for the HSN, blank) keeps what is stored when the product already has a saved
   * row, so an untouched field of an edit form never wipes a saved rate or HSN. A product with no saved row yet gets the blank parts
   * from the GST master when it matches the name well enough (see {@link GstService#defaultsFor}); when nothing is found the defaults
   * 0 and an empty HSN apply. The master is never used to overwrite a stored row. The rate must be one of {@link GstRates#ALLOWED}.
   */
  /** First item code given automatically to a weighed item that was saved without one. */
  static final int FIRST_AUTO_PLU = 101;

  @Transactional
  public PosAttributes save(UUID productId, SoldBy soldBy, String plu, BigDecimal gstPercentIn, String hsn, List<String> barcodes,
                            UUID actor) {
    AdminProduct product = catalog.adminGet(productId);
    Optional<ProductPos> row = repo.find(productId);
    ProductPos stored = row.orElse(ProductPos.defaults(productId));
    boolean rateBlank = gstPercentIn == null;
    boolean hsnBlank = hsn == null || hsn.isBlank();
    GstService.Defaults master = row.isEmpty() && (rateBlank || hsnBlank) ? masterDefaults(product) : null;
    BigDecimal gstPercent = rateBlank ? stored.gstPercent() : GstRates.require(gstPercentIn, "gstPercent");
    String hsnToSave = hsnBlank ? stored.hsn() : hsn.strip();
    String source = rateBlank ? (row.isPresent() ? "STORED" : "DEFAULT") : "USER";
    if (master != null) {
      if (rateBlank && master.gstPercent() != null) {
        gstPercent = master.gstPercent();
        source = "MASTER";
      }
      if (hsnBlank) hsnToSave = master.hsn();
    }
    boolean filled = master != null && (source.equals("MASTER") || hsnBlank);
    String code = plu == null || plu.isBlank() ? null : plu.trim();
    if (soldBy == SoldBy.WEIGHT && code == null) {
      // A loose item (sold by weight) needs a scale item code; none typed: keep the one it has, else take the next free one
      // (Loose Sugar is 101), so "sold by weight" alone is enough to make the counter ask for the weight.
      code = stored.plu() != null && !stored.plu().isBlank() ? stored.plu()
          : repo.nextFreePlu(FIRST_AUTO_PLU).orElseThrow(() -> ApiException.validation("plu", "no free item code left: type one"));
    }
    boolean digits = code != null && code.matches("\\d{1,6}");
    if (soldBy == SoldBy.WEIGHT && (code == null || !digits)) {
      throw ApiException.validation("plu", "weighed items need a numeric item code (PLU)");
    }
    if (code != null && !digits) throw ApiException.validation("plu", "digits only, up to 6");
    if (code != null) code = normalizePlu(code);
    List<String> codes = barcodes == null ? List.of() : barcodes.stream().map(String::strip).filter(c -> !c.isEmpty()).distinct().toList();
    if (codes.stream().anyMatch(c -> !c.matches("[A-Za-z0-9\\-]{4,32}"))) {
      throw ApiException.validation("barcodes", "4 to 32 letters, digits or dashes");
    }
    codes.stream().map(Gtin::checkDigitProblem).flatMap(Optional::stream).findFirst().ifPresent(problem -> {
      throw ApiException.validation("barcodes", problem);
    });
    if (soldBy == SoldBy.WEIGHT && codes.stream().anyMatch(c -> c.length() == 13 && c.startsWith(shop.get().weighedPrefix()))) {
      throw ApiException.validation("barcodes", "a code starting with the scale prefix would be read as a weighed label");
    }
    Optional<ProductPos> samePlu = code == null ? Optional.empty() : repo.findByPlu(code).filter(x -> !x.productId().equals(productId));
    if (samePlu.isPresent()) throw ApiException.conflict("PLU_TAKEN", "Item code already used by another product", Map.of("plu", code));
    repo.save(new ProductPos(productId, soldBy, code, gstPercent, hsnToSave == null ? "" : hsnToSave), clock.instant());
    repo.replaceBarcodes(productId, codes, clock.instant()).ifPresent(taken -> {
      throw ApiException.conflict("BARCODE_TAKEN", "Barcode already belongs to another product", Map.of("barcode", taken));
    });
    catalog.setPosOnly(productId, soldBy == SoldBy.WEIGHT);
    audit.log(actor, "UPDATE", "product_pos", productId, soldBy + " gst " + GstRates.plain(gstPercent) + " barcodes " + codes.size()
        + (filled ? " (from master " + master.rowId() + ")" : ""));
    PosAttributes saved = attributes(productId);
    return new PosAttributes(saved.productId(), saved.soldBy(), saved.plu(), saved.gstPercent(), saved.hsn(), saved.posOnly(), saved.barcodes(),
        source, filled ? master.verification() : null);
  }

  /**
   * Sets only the GST rate of a product, keeping everything else saved (used after a government rate change). A product with no saved row gets
   * the defaults with this rate. Returns false when the rate was already this.
   * @throws ApiException 404 for an unknown product; 400 for a rate not in {@link GstRates#ALLOWED}
   */
  @Transactional
  public boolean applyGstRate(UUID productId, BigDecimal gstPercent, UUID actor) {
    catalog.adminGet(productId);
    BigDecimal rate = GstRates.require(gstPercent, "gstPercent");
    ProductPos p = repo.find(productId).orElse(ProductPos.defaults(productId));
    if (p.gstPercent().compareTo(rate) == 0 && repo.find(productId).isPresent()) return false;
    repo.save(new ProductPos(productId, p.soldBy(), p.plu(), rate, p.hsn()), clock.instant());
    audit.log(actor, "UPDATE", "product_pos", productId, "gst " + GstRates.plain(p.gstPercent()) + " -> " + GstRates.plain(rate) + " (GST master update)");
    return true;
  }

  /** The master's answer for this product's name, category and price; null when the master is not wired in or has no good match. */
  private GstService.Defaults masterDefaults(AdminProduct p) {
    if (gst == null) return null;
    String category = catalog.categoryName(p.categoryId()).orElse(null);
    return gst.defaultsFor(p.nameEn(), category, BigDecimal.valueOf(p.pricePaise(), 2)).orElse(null);
  }

  /** The products among {@code ids} that have saved counter attributes (the others only show defaults). */
  public Set<UUID> configured(Collection<UUID> ids) { return repo.configured(ids); }

  /** Scale labels pad the item code with zeros; the shop types it without them. Both sides are compared without. */
  static String normalizePlu(String digits) { return digits.replaceFirst("^0+(?!$)", ""); }

  /** The barcodes of one product, in code order; empty when it has none. */
  public List<String> barcodesOf(UUID productId) { return repo.barcodesOf(productId); }

  /** Product lookups by id for pricing. */
  public Map<UUID, ProductPos> attributesFor(Collection<UUID> ids) { return repo.forProducts(ids); }

  /**
   * The GST rate and HSN of many products in one query (for quotes and admin lists). A product with no saved counter details comes
   * back as the default 0% / no HSN with {@code configured} false.
   */
  public Map<UUID, ProductGst> gstFor(Collection<UUID> ids) { return repo.gstFor(ids); }

  Map<UUID, ProductData> productsById(Collection<UUID> ids) {
    return catalog.posProducts(ids).stream().collect(Collectors.toMap(ProductData::id, Function.identity()));
  }
}
