package com.vijay.mall.label.app;

import com.vijay.mall.catalog.app.CatalogService;
import com.vijay.mall.catalog.domain.ProductData;
import com.vijay.mall.common.Page;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.inventory.app.InventoryService;
import com.vijay.mall.inventory.infra.InventoryRepository;
import com.vijay.mall.label.domain.LabelData;
import com.vijay.mall.label.domain.LabelElement;
import com.vijay.mall.label.domain.LabelLayout;
import com.vijay.mall.label.domain.LabelTemplate;
import com.vijay.mall.label.domain.LabelTemplate.BarcodeType;
import com.vijay.mall.label.domain.LabelTemplate.Kind;
import com.vijay.mall.label.domain.PackSize;
import com.vijay.mall.label.domain.PrintJob;
import com.vijay.mall.label.domain.RollLayout;
import com.vijay.mall.label.domain.SheetLayout;
import com.vijay.mall.label.infra.LabelHistoryRepository;
import com.vijay.mall.label.render.EscPosRenderer;
import com.vijay.mall.label.render.GujaratiRenderer;
import com.vijay.mall.label.render.ImageLabelRenderer;
import com.vijay.mall.label.render.PdfLabelRenderer;
import com.vijay.mall.label.render.TsplRenderer;
import com.vijay.mall.label.render.ZplRenderer;
import com.vijay.mall.pos.app.BarcodeGenerationService;
import com.vijay.mall.pos.app.BatchBarcodes;
import com.vijay.mall.pos.app.PosCatalogService;
import com.vijay.mall.pos.app.ShopService;
import com.vijay.mall.pos.domain.DisplayNames;
import com.vijay.mall.pos.domain.Gtin;
import com.vijay.mall.pos.domain.PosRecords.ProductPos;
import com.vijay.mall.pos.domain.SoldBy;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Prints barcode labels: gathers the data of each variant, gives a variant without a barcode a store-internal one, lays the
 * labels out with the template and renders them as PDF, printer language (TSPL, ZPL, ESC/POS) or a JSON description. Every print is
 * logged in the history and the audit log.
 */
@Service
public class LabelService {
  /** Most labels of one variant in a print. */
  public static final int MAX_COPIES = 500;
  /** Most labels in one print request. */
  public static final int MAX_LABELS = 2000;
  /** Most different variants in one print request. */
  public static final int MAX_ITEMS = 200;
  /** Farthest a print can be moved on the roll, in millimetres. */
  public static final int MAX_OFFSET_MM = 10;
  /** The word that asks for one label per unit in stock. */
  public static final String FROM_STOCK = "fromStock";

  /** The output format. */
  public enum Mode {
    PDF("application/pdf", "labels.pdf"), TSPL("text/plain;charset=ISO-8859-1", "labels.tspl"), ZPL("text/plain;charset=US-ASCII", "labels.zpl"),
    ESCPOS("application/octet-stream", "labels.escpos"), JSON("application/json", "labels.json"),
    /** Roll labels as pictures at the exact sticker size, printed by the Windows program through the printer's driver. */
    WINDOWS("application/json", "labels.json");

    private final String contentType;
    private final String filename;

    Mode(String contentType, String filename) {
      this.contentType = contentType;
      this.filename = filename;
    }

    /** The HTTP content type of the output. */
    public String contentType() { return contentType; }

    /** The suggested file name. */
    public String filename() { return filename; }
  }

  /**
   * One variant to print. {@code copies} is a whole number 1 to 500 or the word {@code fromStock}. {@code lotId} (optional) prints the
   * labels of one stock lot: its price, MRP, dates and batch, with a barcode of its own that bills that price at the counter.
   */
  @Schema(name = "LabelPrintItem")
  public record Item(UUID variantId, Object copies, UUID lotId) {
    /** Labels that belong to no lot in particular. */
    public Item(UUID variantId, Object copies) { this(variantId, copies, null); }
  }

  /**
   * A print request. {@code startPosition} (1-based) is only for SHEET templates. The dates and batch are printed on every label
   * of the request when the template has those fields. The offsets (null = 0, at most 10 mm each way) move a TSPL or ZPL print on the roll.
   */
  public record Request(UUID templateId, List<Item> items, Mode mode, Integer startPosition, LocalDate packedOn, LocalDate bestBefore,
                        String batchNo, Double offsetXMm, Double offsetYMm) {
    /** A request that does not move the print on the roll. */
    public Request(UUID templateId, List<Item> items, Mode mode, Integer startPosition, LocalDate packedOn, LocalDate bestBefore, String batchNo) {
      this(templateId, items, mode, startPosition, packedOn, bestBefore, batchNo, null, null);
    }
  }

  /**
   * The answer: {@code bytes} for PDF and the printer languages, {@code json} for the JSON mode (the other is null).
   *
   * @param labels how many labels were printed
   * @param pages how many pages (sheets) the PDF or JSON has; the number of labels for thermal templates
   */
  public record Printed(Mode mode, byte[] bytes, Map<String, Object> json, int labels, int pages) {}

  private final LabelTemplateService templates;
  private final CatalogService catalog;
  private final PosCatalogService posCatalog;
  private final BarcodeGenerationService generation;
  private final InventoryService inventory;
  private final ShopService shop;
  private final LabelLotSource lots;
  private final LabelHistoryRepository history;
  private final RuntimeSettings settings;
  private final GujaratiRenderer gujarati;
  private final PdfLabelRenderer pdf;
  private final ImageLabelRenderer images;
  private final TsplRenderer tspl;
  private final ZplRenderer zpl;
  private final EscPosRenderer escPos;
  private final AuditService audit;
  private final Clock clock;
  private final LabelShopDetails details;
  private BatchBarcodes batchCodes;

  /** Optional (plain unit tests run without it): barcodes made per batch when the admin picks that. */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setBatchBarcodes(BatchBarcodes batchCodes) { this.batchCodes = batchCodes; }

  /** Creates the service. */
  public LabelService(LabelTemplateService templates, CatalogService catalog, PosCatalogService posCatalog, BarcodeGenerationService generation,
                      InventoryService inventory, ShopService shop, LabelLotSource lots, LabelHistoryRepository history, RuntimeSettings settings,
                      GujaratiRenderer gujarati, PdfLabelRenderer pdf, TsplRenderer tspl, ZplRenderer zpl, EscPosRenderer escPos,
                      AuditService audit, Clock clock, LabelShopDetails details) {
    this.templates = templates;
    this.catalog = catalog;
    this.posCatalog = posCatalog;
    this.generation = generation;
    this.inventory = inventory;
    this.shop = shop;
    this.lots = lots;
    this.history = history;
    this.settings = settings;
    this.gujarati = gujarati;
    this.pdf = pdf;
    this.images = new ImageLabelRenderer(pdf);
    this.tspl = tspl;
    this.zpl = zpl;
    this.escPos = escPos;
    this.audit = audit;
    this.clock = clock;
    this.details = details;
  }

  /** The print history, newest first; {@code variantId} may be null for all variants. */
  public Page<LabelHistoryRepository.Row> history(UUID variantId, int page, int size) {
    return history.page(variantId, Math.max(0, page), Page.clampSize(size));
  }

  /**
   * How one label of an unsaved template looks: the same layout a print makes, with the item's data (its own barcode, newest purchase,
   * veg mark) or, without an item, a sample packed item. Nothing is saved and no barcode is made. {@code fits} false means the label
   * needs {@code neededMm} of height and has {@code availableMm}.
   */
  public Map<String, Object> preview(LabelTemplateService.Input in, UUID variantId) {
    String name = in.name() == null || in.name().isBlank() ? "Preview" : in.name();
    LabelTemplate t = templates.validate(new LabelTemplateService.Input(name, in.kind(), in.widthMm(), in.heightMm(), in.columns(), in.rows(),
        in.gapXMm(), in.gapYMm(), in.marginLeftMm(), in.marginTopMm(), in.barcodeType(), in.fields()), null, false);
    LabelShopDetails.Shop s = details == null ? null : details.shop();
    if (s == null) s = new LabelShopDetails.Shop("", "", "", null);
    String shopName = shop.get().shopName();
    LabelData data;
    if (variantId != null) {
      ProductData p = catalog.posProducts(List.of(variantId)).stream().findFirst().orElseThrow(() -> ApiException.notFound("Variant"));
      String variant = catalog.posVariantNames(List.of(variantId)).getOrDefault(variantId, "");
      String barcode = posCatalog.barcodesOf(variantId).stream()
          .filter(c -> t.barcodeType() != BarcodeType.EAN13 || c.length() == 13 && Gtin.isValid(c)).findFirst().orElse(SAMPLE_EAN);
      Map<UUID, String> marks = details == null ? Map.of() : details.marks(List.of(variantId));
      data = data(new Request(t.id(), List.of(new Item(variantId, 1)), Mode.JSON, null, null, null, null), p, shopName,
          DisplayNames.of(p.nameEn(), variant, ""), barcode, s, marks.get(variantId), null);
    } else {
      LocalDate today = LocalDate.now(clock);
      data = new LabelData(shopName, "Walnut (Akhrot)", "અખરોટ", "250 g", 45000, 38500, "Rs 154.00/100 g", today, today.plusYears(1), "VSM2027",
          SAMPLE_EAN, s.repackedBy(), s.mobile(), s.fssai(), "VEG", s.logo());
    }
    LabelLayout.Layout layout = LabelLayout.layout(t, data);
    Map<String, Object> out = new java.util.LinkedHashMap<>();
    out.put("widthMm", t.widthMm());
    out.put("heightMm", t.heightMm());
    out.put("fits", layout.fits());
    out.put("neededMm", Math.round(layout.neededMm() * 10) / 10.0);
    out.put("availableMm", Math.round(layout.availableMm() * 10) / 10.0);
    out.put("elements", layout.elements().stream().map(LabelJson::element).toList());
    out.put("logoPng", data.logo() == null ? null : java.util.Base64.getEncoder().encodeToString(data.logo()));
    List<String> missing = new ArrayList<>();
    if (t.fields().repackedBy() && (s.repackedBy() == null || s.repackedBy().isBlank())) missing.add("shopName");
    if (t.fields().mobile() && (s.mobile() == null || s.mobile().isBlank())) missing.add("phone");
    if (t.fields().fssai() && (s.fssai() == null || s.fssai().isBlank())) missing.add("fssaiLicence");
    if (t.fields().logo() && s.logo() == null) missing.add("logo");
    out.put("missingShopDetails", missing);
    return out;
  }

  private static final String SAMPLE_EAN = "2900000000018";

  /**
   * Prints labels. A variant without a barcode gets a store-internal one first (so the label scans at the counter).
   *
   * @throws ApiException 404 for an unknown template or variant; 400 for a bad quantity, more than 2000 labels, a start position
   *     outside the sheet, a mode the template cannot use, a label that does not fit, an item sold by weight, or Gujarati names
   *     when the server cannot draw them
   */
  @Transactional
  public Printed print(Request req, UUID actor) {
    LabelTemplate t = templates.get(req.templateId());
    if (req.mode() == null) throw ApiException.validation("mode", "PDF, TSPL, ZPL, ESCPOS, JSON or WINDOWS");
    if (t.kind() == Kind.SHEET && req.mode() != Mode.PDF && req.mode() != Mode.JSON) {
      throw ApiException.validation("mode", "sheet templates print as PDF or JSON; thermal printer languages need a THERMAL template");
    }
    if (t.kind() == Kind.THERMAL && t.columns() > 1 && req.mode() == Mode.ESCPOS) {
      throw ApiException.validation("mode", "a roll with " + t.columns() + " labels across prints as PDF, TSPL, ZPL or JSON; ESC/POS receipt printers print one label at a time");
    }
    int start = startPosition(t, req.startPosition());
    List<Item> items = req.items();
    if (items == null || items.isEmpty() || items.size() > MAX_ITEMS) throw ApiException.validation("items", "1 to " + MAX_ITEMS + " variants");
    if (req.packedOn() != null && req.bestBefore() != null && req.bestBefore().isBefore(req.packedOn())) {
      throw ApiException.validation("bestBefore", "must not be before the packing date");
    }
    List<UUID> ids = items.stream().map(Item::variantId).distinct().toList();
    Map<UUID, ProductData> products = catalog.posProducts(ids).stream().collect(Collectors.toMap(ProductData::id, Function.identity()));
    for (int i = 0; i < items.size(); i++) {
      if (!products.containsKey(items.get(i).variantId())) throw ApiException.validation("items[" + i + "].variantId", "unknown variant");
    }
    Map<UUID, LabelLotSource.LotDetail> chosen = new java.util.HashMap<>();
    for (int i = 0; i < items.size(); i++) {
      Item item = items.get(i);
      if (item.lotId() == null) continue;
      chosen.put(item.lotId(), lots.lot(item.lotId()).filter(l -> l.variantId().equals(item.variantId()))
          .orElseThrow(() -> ApiException.validation("items[" + items.indexOf(item) + "].lotId", "unknown stock lot of this item")));
    }
    List<Integer> copies = copies(items, ids, chosen);
    int total = copies.stream().mapToInt(Integer::intValue).sum();
    if (total > MAX_LABELS) throw ApiException.validation("items", "at most " + MAX_LABELS + " labels per print, this asks for " + total);
    PrintJob job = new PrintJob(t, settings.getInt(Settings.LABEL_DPI), start, entries(t, req, items, products, copies, chosen, actor),
        offset("offsetXMm", req.offsetXMm()), offset("offsetYMm", req.offsetYMm()));
    guardGujarati(job, req.mode());
    Printed printed = render(job, req.mode());
    record(job, req.mode(), actor);
    return printed;
  }

  private static double offset(String field, Double mm) {
    if (mm == null) return 0;
    if (mm.isNaN() || Math.abs(mm) > MAX_OFFSET_MM) throw ApiException.validation(field, "-" + MAX_OFFSET_MM + " to " + MAX_OFFSET_MM + " mm");
    return mm;
  }

  private static int startPosition(LabelTemplate t, Integer given) {
    int start = given == null ? 1 : given;
    if (t.kind() == Kind.THERMAL && start != 1) throw ApiException.validation("startPosition", "only sheet templates have a start position");
    if (start < 1 || start > t.perPage()) throw ApiException.validation("startPosition", "1 to " + t.perPage());
    return start;
  }

  /** The label count of each item, in request order. */
  private List<Integer> copies(List<Item> items, List<UUID> ids, Map<UUID, LabelLotSource.LotDetail> chosen) {
    Map<UUID, InventoryRepository.Stock> stocks = items.stream().anyMatch(i -> isFromStock(i.copies())) ? inventory.stocks(ids) : Map.of();
    List<Integer> out = new ArrayList<>();
    for (int i = 0; i < items.size(); i++) {
      Item item = items.get(i);
      String field = "items[" + i + "].copies";
      int n;
      if (isFromStock(item.copies())) {
        int stock = item.lotId() != null ? chosen.get(item.lotId()).left() : stocks.containsKey(item.variantId()) ? stocks.get(item.variantId()).qty() : 0;
        if (stock <= 0) throw ApiException.validation(field, "there is no stock to print labels for");
        n = Math.min(stock, MAX_COPIES);
      } else if (item.copies() instanceof Integer c && c >= 1 && c <= MAX_COPIES) {
        n = c;
      } else {
        throw ApiException.validation(field, "a whole number from 1 to " + MAX_COPIES + " or \"" + FROM_STOCK + "\"");
      }
      out.add(n);
    }
    return out;
  }

  private static boolean isFromStock(Object copies) { return copies instanceof String s && FROM_STOCK.equalsIgnoreCase(s.strip()); }

  private List<PrintJob.Entry> entries(LabelTemplate t, Request req, List<Item> items, Map<UUID, ProductData> products, List<Integer> counts,
                                       Map<UUID, LabelLotSource.LotDetail> chosen, UUID actor) {
    List<UUID> ids = items.stream().map(Item::variantId).distinct().toList();
    Map<UUID, String> variantNames = catalog.posVariantNames(ids);
    Map<UUID, ProductPos> attributes = posCatalog.attributesFor(ids);
    String shopName = shop.get().shopName();
    LabelShopDetails.Shop shopDetails = details == null ? null : details.shop();
    if (shopDetails == null) shopDetails = new LabelShopDetails.Shop("", "", "", null);
    Map<UUID, String> marks = details == null ? Map.of() : details.marks(ids);
    List<PrintJob.Entry> out = new ArrayList<>();
    for (int i = 0; i < items.size(); i++) {
      ProductData p = products.get(items.get(i).variantId());
      ProductPos pos = attributes.get(p.id());
      if (pos != null && pos.soldBy() == SoldBy.WEIGHT) {
        throw ApiException.validation("items[" + i + "].variantId", p.nameEn() + " is sold by weight and has no pack barcode to print");
      }
      LabelLotSource.LotDetail lot = items.get(i).lotId() == null ? null : chosen.get(items.get(i).lotId());
      // the lot's barcode replaces the item's own: none is made for the item just to print a lot
      String barcode = lot != null && batchCodes != null ? posCatalog.barcodesOf(p.id()).stream().findFirst().orElse("") : barcodeFor(t.barcodeType(), p.id(), actor);
      String variant = variantNames.getOrDefault(p.id(), "");
      LabelData data = data(req, p, shopName, DisplayNames.of(p.nameEn(), variant, ""), barcode, shopDetails, marks.get(p.id()), lot);
      LabelTemplate lt = t;
      if (lot != null && batchCodes != null) {
        String productCode = pos != null && pos.plu() != null && !pos.plu().isBlank() ? pos.plu() : barcode;
        barcode = batchCodes.codeForLot(p.id(), items.get(i).lotId(), new BatchBarcodes.Source(productCode, variant.isBlank() ? p.packSize() : variant,
            data.batchNo(), data.bestBefore(), data.packedOn(), data.mrpPaise()), t.barcodeType() != BarcodeType.QR, data.pricePaise(), generation::nextNumber);
        data = data.withBarcode(barcode);
        if (t.barcodeType() == BarcodeType.EAN13 && !barcode.matches("\\d{13}")) lt = t.withBarcodeType(BarcodeType.CODE128);
      } else if (batchCodes != null && batchCodes.enabled() && t.barcodeType() != BarcodeType.QR) {
        String productCode = pos != null && pos.plu() != null && !pos.plu().isBlank() ? pos.plu() : barcode;
        Optional<String> code = batchCodes.codeFor(p.id(), new BatchBarcodes.Source(productCode, variant.isBlank() ? p.packSize() : variant,
            data.batchNo(), data.bestBefore(), data.packedOn(), p.mrpPaise()));
        if (code.isPresent()) {
          barcode = code.get();
          data = data.withBarcode(barcode);
          lt = t.withBarcodeType(BarcodeType.CODE128);
        }
      }
      LabelLayout.Layout layout = LabelLayout.layout(lt, data);
      if (!layout.fits()) {
        throw ApiException.validation("templateId", "the label for " + p.nameEn() + " does not fit the template: it needs " + Math.round(layout.neededMm())
            + " mm of height and has " + Math.round(layout.availableMm()) + " mm");
      }
      out.add(new PrintJob.Entry(p.id(), DisplayNames.of(p.nameEn(), variant, p.packSize()), counts.get(i), layout.elements(), lt.barcodeType(), barcode));
    }
    return out;
  }

  private LabelData data(Request req, ProductData p, String shopName, String name, String barcode, LabelShopDetails.Shop s, String mark,
                         LabelLotSource.LotDetail chosen) {
    LabelLotSource.LotInfo lot = chosen != null ? chosen.info() : lots.lotFor(p.id()).orElse(new LabelLotSource.LotInfo(null, null, null));
    long price = chosen != null && chosen.pricePaise() != null ? chosen.pricePaise() : p.pricePaise();
    long mrp = Math.max(price, chosen != null && chosen.mrpPaise() != null ? chosen.mrpPaise() : p.mrpPaise());
    String batch = req.batchNo() == null || req.batchNo().isBlank() ? lot.batchNo() : req.batchNo().strip();
    return new LabelData(shopName, name, p.nameGu(), p.packSize(), chosen == null ? p.mrpPaise() : mrp, price,
        PackSize.pricePerUnit(p.packSize(), price).orElse(null), req.packedOn() == null ? lot.packedOn() : req.packedOn(),
        req.bestBefore() == null ? lot.bestBefore() : req.bestBefore(), batch, barcode, s.repackedBy(), s.mobile(), s.fssai(), mark, s.logo());
  }

  /**
   * The code to print: for EAN-13 the variant's own valid EAN-13, for Code 128 and QR its first barcode. A variant without a fitting
   * barcode gets a store-internal EAN-13 (which also fits the other two symbologies).
   */
  private String barcodeFor(BarcodeType type, UUID variantId, UUID actor) {
    List<String> own = posCatalog.barcodesOf(variantId);
    for (String code : own) {
      if (type != BarcodeType.EAN13 || code.length() == 13 && Gtin.isValid(code)) return code;
    }
    return generation.generate(variantId, actor).barcode();
  }

  private void guardGujarati(PrintJob job, Mode mode) {
    if (mode == Mode.JSON || gujarati.available()) return;
    boolean needed = job.entries().stream().flatMap(e -> e.elements().stream())
        .anyMatch(e -> e instanceof LabelElement.Text t && t.gujarati());
    if (!needed) return;
    throw ApiException.validation("mode", mode == Mode.PDF || mode == Mode.WINDOWS ? "Gujarati text cannot be drawn on this server; use JSON mode and let the app draw it"
        : "Gujarati names need PDF or image mode");
  }

  private Printed render(PrintJob job, Mode mode) {
    int labels = job.totalLabels();
    boolean sheet = job.template().kind() == Kind.SHEET;
    int pages = sheet ? SheetLayout.pages(job.template(), job.startPosition(), labels) : RollLayout.rowCount(job.template(), labels);
    return switch (mode) {
      case PDF -> new Printed(mode, pdf.render(job), null, labels, pages);
      case TSPL -> new Printed(mode, tspl.render(job), null, labels, pages);
      case ZPL -> new Printed(mode, zpl.render(job), null, labels, pages);
      case ESCPOS -> new Printed(mode, escPos.render(job), null, labels, pages);
      case JSON -> new Printed(mode, null, LabelJson.of(job), labels, pages);
      case WINDOWS -> new Printed(mode, null, images.render(job), labels, pages);
    };
  }

  private void record(PrintJob job, Mode mode, UUID actor) {
    var now = clock.instant();
    for (PrintJob.Entry e : job.entries()) {
      history.insert(new LabelHistoryRepository.Row(UUID.randomUUID(), now, actor, null, job.template().id(), job.template().name(), e.variantId(),
          e.name(), e.copies(), mode.name()));
    }
    audit.log(actor, "PRINT", "label", job.template().id(), mode + " " + job.totalLabels() + " labels for " + job.entries().size() + " variants");
  }
}
