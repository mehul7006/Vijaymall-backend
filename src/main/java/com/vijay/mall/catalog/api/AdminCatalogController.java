package com.vijay.mall.catalog.api;

import com.vijay.mall.catalog.app.CatalogService;
import com.vijay.mall.catalog.app.ImageStore;
import com.vijay.mall.catalog.app.ProductPatch;
import com.vijay.mall.catalog.domain.AdminCategory;
import com.vijay.mall.catalog.domain.AdminProduct;
import com.vijay.mall.catalog.domain.AdminProductRow;
import com.vijay.mall.catalog.domain.HotBanner;
import com.vijay.mall.common.Limits;
import com.vijay.mall.common.Page;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.idem.AdminOps;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.common.tax.ProductGst;
import com.vijay.mall.pos.app.PosCatalogService;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Admin REST endpoints for managing the catalog: products and their variants, stock adjustments, product images,
 * categories and hot-sale banners.
 * <p>Everything under {@code /api/v1/admin} is restricted to the ADMIN role by the security configuration. Calls that are not
 * naturally repeat-safe (create product, create category, stock adjustment) accept an optional {@code Idempotency-Key} header
 * so a double tap applies the action once.
 */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminCatalogController {
  private AdminOps ops;

  /** Makes repeats of an admin action with the same Idempotency-Key harmless (plain unit tests build the controller without it). */
  @Autowired
  void setOps(AdminOps ops) { this.ops = ops; }

  /**
   * Request body to create or fully update a single product (one sellable variant).
   * <p>Amounts are integer paise. {@code qtyOnHand} and {@code lowThreshold} left out mean "keep the current value" on an edit;
   * a new product then starts with 0 stock and the default alert level of 5. {@code variantName} / {@code variantOrder} are
   * applied after the save when given.
   */
  public record ProductBody(@NotNull UUID categoryId, @NotBlank @Size(max = Limits.NAME) String nameEn,
                            @NotBlank @Size(max = Limits.NAME) String nameGu, @Size(max = Limits.DESCRIPTION) String description,
                            @NotNull @Min(0) @Max(Limits.MAX_PRICE_PAISE) Long mrpPaise,
                            @NotNull @Min(0) @Max(Limits.MAX_PRICE_PAISE) Long pricePaise, @Size(max = 30) String unit,
                            @Size(max = 40) String packSize, Boolean active, Boolean hotSale, Instant hotStart, Instant hotEnd,
                            Boolean earnsCoins, Boolean coinRedeemable, @Min(0) Integer qtyOnHand, @Min(0) Integer lowThreshold,
                            UUID productGroupId, @Size(max = 60) String variantName, Integer variantOrder) {
    CatalogService.ProductInput toInput() {
      return new CatalogService.ProductInput(categoryId, nameEn, nameGu, description, mrpPaise, pricePaise, unit,
          packSize, active == null || active, Boolean.TRUE.equals(hotSale), hotStart, hotEnd,
          earnsCoins == null || earnsCoins, coinRedeemable == null || coinRedeemable,
          // left out (-1) means "keep what is there" on an edit; a new product then starts at 0 stock and the default alert level of 5
          qtyOnHand == null ? -1 : qtyOnHand, lowThreshold == null ? -1 : lowThreshold, productGroupId);
    }
  }
  /**
   * Documentation of the PATCH body for Swagger: every key is optional, an omitted key keeps the current value and an explicit
   * {@code null} clears {@code hotStart}, {@code hotEnd} and {@code description}. The endpoint itself reads a free JSON map so
   * that "omitted" and "null" stay different; this record only publishes the keys. {@code qtyOnHand} and {@code productGroupId}
   * are not accepted (stock only moves through the stock endpoint).
   */
  @Schema(name = "ProductPatchBody", description = "Partial product edit: only the keys present change; explicit null clears hotStart, hotEnd and description")
  public record ProductPatchBody(
      @Schema(description = "Move the product to this category") UUID categoryId,
      @Schema(description = "English name; not blank when present") @Size(max = Limits.NAME) String nameEn,
      @Schema(description = "Gujarati name; not blank when present") @Size(max = Limits.NAME) String nameGu,
      @Schema(description = "Description; null clears it", nullable = true) @Size(max = Limits.DESCRIPTION) String description,
      @Schema(description = "MRP in paise (whole number, 0 to 100,000,000, not below the price)") @Min(0) @Max(Limits.MAX_PRICE_PAISE) Long mrpPaise,
      @Schema(description = "Selling price in paise (whole number, 0 to 100,000,000)") @Min(0) @Max(Limits.MAX_PRICE_PAISE) Long pricePaise,
      @Schema(description = "Unit such as kg, pack, piece") @Size(max = 30) String unit,
      @Schema(description = "Pack size label such as 500 g") @Size(max = 40) String packSize,
      @Schema(description = "false hides the product from the shop") Boolean active,
      @Schema(description = "Hot-sale flag") Boolean hotSale,
      @Schema(description = "Hot-sale window start (ISO instant with Z or offset, zone-less = India time, or a plain date); null clears it", nullable = true) Instant hotStart,
      @Schema(description = "Hot-sale window end, same formats as hotStart; null clears it", nullable = true) Instant hotEnd,
      @Schema(description = "Whether buying earns coins") Boolean earnsCoins,
      @Schema(description = "Whether coins can pay for it") Boolean coinRedeemable,
      @Schema(description = "Low-stock alert level (0 or more)") Integer lowThreshold,
      @Schema(description = "Variant label such as Large; null clears it", nullable = true) @Size(max = 60) String variantName,
      @Schema(description = "Variant display order") Integer variantOrder) {}
  /** A new variant (size, flavour, colour) of an existing product; name, description and category are copied from it. */
  public record VariantBody(@Size(max = 60) String variantName, @Size(max = 40) String packSize, @Size(max = 30) String unit,
                            @Min(0) @Max(Limits.MAX_PRICE_PAISE) long mrpPaise, @Min(0) @Max(Limits.MAX_PRICE_PAISE) long pricePaise,
                            Boolean active, @Min(0) Integer qtyOnHand, @Min(0) Integer lowThreshold, Integer variantOrder) {
    CatalogService.VariantInput toInput() {
      return new CatalogService.VariantInput(variantName, packSize, unit, mrpPaise, pricePaise, active,
          qtyOnHand == null ? 0 : qtyOnHand, lowThreshold == null ? -1 : lowThreshold, variantOrder);
    }
  }

  /** What every variant of a product shares. */
  public record GroupBody(@NotNull UUID categoryId, @NotBlank @Size(max = Limits.NAME) String nameEn,
                          @NotBlank @Size(max = Limits.NAME) String nameGu, @Size(max = Limits.DESCRIPTION) String description,
                          Boolean hotSale, Instant hotStart, Instant hotEnd, Boolean earnsCoins, Boolean coinRedeemable,
                          Boolean active) {
    CatalogService.GroupInput toInput() {
      return new CatalogService.GroupInput(categoryId, nameEn, nameGu, description, hotSale, hotStart, hotEnd, earnsCoins,
          coinRedeemable, active);
    }
  }

  /**
   * Request body for a manual stock change: {@code delta} is relative (positive adds, negative removes) and {@code reason} is
   * {@code ADJUST} for a correction, anything else is recorded as a restock. A delta is a whole number of at most 1,000,000 either way.
   */
  public record StockBody(@Min(-Limits.MAX_STOCK_DELTA) @Max(Limits.MAX_STOCK_DELTA) int delta, @Size(max = 30) String reason) {}
  /**
   * Request body to create or update a category; a missing {@code sortOrder} means 0 and a missing {@code active} means active.
   */
  public record CategoryBody(@NotBlank @Size(max = Limits.NAME) String nameEn, @NotBlank @Size(max = Limits.NAME) String nameGu,
                             Integer sortOrder, Boolean active) {}
  /**
   * Request body to create or update a hot-sale banner; a missing {@code active} means active and a null start or end means no limit.
   */
  public record BannerBody(@NotBlank @Size(max = Limits.TEXT) String title, @Size(max = Limits.TEXT) String subtitle,
                           @Size(max = 500) String imageUrl, Instant startAt, Instant endAt, Boolean active) {}

  private final CatalogService catalog;
  private final ImageStore images;
  private final PosCatalogService pos;

  /** Creates the controller with the catalog service, the image store used for product pictures and the pos service that holds GST rates. */
  public AdminCatalogController(CatalogService catalog, ImageStore images, PosCatalogService pos) {
    this.catalog = catalog;
    this.images = images;
    this.pos = pos;
  }

  /**
   * Lists products for the admin screen, including inactive and counter-only ones, with stock numbers.
   * @param q optional text matched against the English and Gujarati names
   * @param categoryId optional category filter
   * @param hotSale optional: true for products flagged hot sale, false for the others
   * @param active optional: true for active products, false for retired ones
   * @param lowStock true to keep only products at or below their stock alert level
   * @param sort {@code name} (default), {@code lowStock} (emptiest first) or {@code updated} (most recently changed first); another value answers 400 {@code fields.sort}
   * @param page zero-based page number
   * @param size page size (clamped by the service)
   */
  @GetMapping("/products")
  public Page<AdminProductRow> list(@RequestParam(required = false) String q,
                                 @RequestParam(required = false) UUID categoryId,
                                 @RequestParam(required = false) Boolean hotSale,
                                 @RequestParam(required = false) Boolean active,
                                 @RequestParam(defaultValue = "false") boolean lowStock,
                                 @RequestParam(required = false) String sort,
                                 @RequestParam(defaultValue = "0") int page,
                                 @RequestParam(defaultValue = "20") int size) {
    Page<AdminProduct> found = catalog.adminList(q, categoryId, hotSale, active, lowStock, sort, page, size);
    // GST is read fresh for the page in one query: the list itself may come from the catalog cache, the rates must never be stale
    Map<UUID, ProductGst> gst = pos.gstFor(found.items().stream().map(AdminProduct::id).toList());
    Map<UUID, String> weighed = catalog.weighedUnits(gst.keySet());
    return found.withItems(found.items().stream().map(p -> AdminProductRow.of(p, gst.getOrDefault(p.id(), ProductGst.UNSET), weighed.containsKey(p.id()))).toList());
  }

  /**
   * Creates a product with its opening stock; answers 201 Created.
   * <p>Repeating the call with the same {@code Idempotency-Key} returns the product created the first time instead of a second one.
   * Validation errors: negative price, or MRP below the price.
   */
  @PostMapping("/products")
  @ResponseStatus(HttpStatus.CREATED)
  public AdminProduct create(@Valid @RequestBody ProductBody b, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
    return AdminOps.run(ops, key, "product-create", CurrentUser.id(), AdminOps.fingerprint(b), () -> {
      AdminProduct created = catalog.create(b.toInput(), CurrentUser.id());
      return b.variantName() == null && b.variantOrder() == null ? created
          : catalog.setVariant(created.id(), b.variantName(), b.variantOrder(), CurrentUser.id());
    }, p -> p.id().toString(), ref -> catalog.adminGet(UUID.fromString(ref)));
  }

  /**
   * Returns one product with its stock numbers and its saved GST rate and HSN ({@code gstConfigured} false when none was saved);
   * 404 {@code NOT_FOUND} when the id is unknown.
   */
  @GetMapping("/products/{id}")
  public AdminProductRow get(@PathVariable UUID id) {
    AdminProduct p = catalog.adminGet(id);
    return AdminProductRow.of(p, pos.gstFor(List.of(id)).getOrDefault(id, ProductGst.UNSET), catalog.weighedUnits(List.of(id)).containsKey(id));
  }

  /**
   * Replaces a product's details, stock level and alert threshold. PUT means replace: send the whole form, and use PATCH for a partial edit.
   * <p>What an omitted key does:
   * <ul>
   * <li>kept: {@code qtyOnHand}, {@code lowThreshold}, {@code productGroupId}, {@code unit} (the current unit stays), {@code variantName}
   * and {@code variantOrder} (changed only when sent);</li>
   * <li>cleared: {@code hotStart}, {@code hotEnd}, {@code description} and {@code packSize} (both stored as empty text);</li>
   * <li>reset to the default: {@code active} true, {@code hotSale} false, {@code earnsCoins} true, {@code coinRedeemable} true.</li>
   * </ul>
   * <p>A changed {@code qtyOnHand} is recorded as an {@code ADJUST} stock movement. Same price validation as creating.
   */
  @PutMapping("/products/{id}")
  public AdminProduct update(@PathVariable UUID id, @Valid @RequestBody ProductBody b) {
    AdminProduct updated = catalog.update(id, b.toInput(), CurrentUser.id());
    return b.variantName() == null && b.variantOrder() == null ? updated
        : catalog.setVariant(id, b.variantName(), b.variantOrder(), CurrentUser.id());
  }

  /**
   * Changes only the fields present in the JSON body; everything else (including stock) stays as it is.
   * <p>Accepted keys are those of the PUT body except {@code qtyOnHand} (a 400: use the stock endpoint) and {@code productGroupId}.
   * An explicit {@code null} clears {@code hotStart}, {@code hotEnd} and {@code description}. Same price and window validation as PUT.
   */
  @PatchMapping("/products/{id}")
  public AdminProduct patch(@PathVariable UUID id, @RequestBody @Schema(implementation = ProductPatchBody.class) Map<String, Object> body) {
    return catalog.patch(id, new ProductPatch(body), CurrentUser.id());
  }

  /**
   * Body of the bulk hot-sale change.
   * @param ids the products, 1 to 200
   * @param hotSale true to put them on hot sale, false to take them off
   * @param hotStart optional start of the window (ISO instant, zone-less date-time or plain date, India time); null means no start
   * @param hotEnd optional end of the window, same formats; null means no end
   */
  public record HotSaleBody(@NotNull @Size(min = 1, max = 200) List<@NotNull UUID> ids, @NotNull Boolean hotSale, Instant hotStart, Instant hotEnd) {}

  /**
   * Puts many products on hot sale, or takes them off, in one call: all or nothing, one audit entry and one catalog announcement.
   * The window replaces each product's old window. Repeating the call with the same {@code Idempotency-Key} changes nothing more.
   * Answers 404 (nothing changed) when an id is unknown, 400 {@code fields.ids} for an empty or longer than 200 list.
   */
  @PatchMapping("/products/hot-sale")
  public CatalogService.HotSaleResult hotSale(@Valid @RequestBody HotSaleBody b, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
    return AdminOps.runStored(ops, key, "product-hot-sale", CurrentUser.id(), AdminOps.fingerprint(b),
        () -> catalog.setHotSale(b.ids(), b.hotSale(), b.hotStart(), b.hotEnd(), CurrentUser.id()), CatalogService.HotSaleResult.class);
  }

  /**
   * Deletes a product that was never sold, received or reviewed; otherwise switches it off instead.
   * <p>Always answers 200 with {@code deleted}, {@code deactivated} and a {@code reason}; 404 for an unknown id.
   */
  @DeleteMapping("/products/{id}")
  public CatalogService.DeleteResult delete(@PathVariable UUID id) { return catalog.deleteProduct(id, CurrentUser.id()); }

  /** Every variant of the product this id belongs to, including inactive ones, with stock. */
  @GetMapping("/products/{id}/variants")
  public List<AdminProduct> variants(@PathVariable UUID id) { return catalog.adminVariants(id); }

  /** Adds a variant (another size, flavour or colour) to this product. */
  @PostMapping("/products/{id}/variants")
  @ResponseStatus(HttpStatus.CREATED)
  public AdminProduct addVariant(@PathVariable UUID id, @Valid @RequestBody VariantBody b) {
    return catalog.addVariant(id, b.toInput(), CurrentUser.id());
  }

  /** Edits the name, description, category and flags that all variants of a product share; leaving {@code active} out keeps the current value. */
  @PutMapping("/product-groups/{id}")
  public List<AdminProduct> updateGroup(@PathVariable UUID id, @Valid @RequestBody GroupBody b) {
    return catalog.updateGroup(id, b.toInput(), CurrentUser.id());
  }

  /**
   * Adds or removes stock by a relative amount and records a stock movement.
   * <p>Because the change is relative, send an {@code Idempotency-Key} so that a double tap on "+50" is applied only once.
   */
  @PostMapping("/products/{id}/stock")
  public AdminProduct stock(@PathVariable UUID id, @Valid @RequestBody StockBody b, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
    // a delta is relative, so a double tap on "+50" must not add 100: the same key applies it once
    return AdminOps.run(ops, key, "stock-adjust:" + id, CurrentUser.id(), AdminOps.fingerprint(id, b),
        () -> catalog.restock(id, b.delta(), b.reason(), CurrentUser.id()), p -> id.toString(), ref -> catalog.adminGet(id));
  }

  /** Stock history, newest first. Leave productId out for every product. */
  @GetMapping("/stock-movements")
  public Page<CatalogService.StockMovementView> stockMovements(@RequestParam(required = false) UUID productId,
                                                              @RequestParam(defaultValue = "0") int page,
                                                              @RequestParam(defaultValue = "20") int size) {
    return catalog.stockMovements(productId, page, size);
  }

  /**
   * Uploads a product picture (multipart field {@code file}), stores a 400 px and a 1000 px version and links it to the product.
   * <p>A validation error is returned for an empty file, a file that is not an image, or one that is too large.
   * @param variants {@code one} (default) sets the picture on this pack only; {@code missing} also on the other packs of the
   *                 product that have none; {@code all} on every pack, replacing existing pictures
   */
  @PostMapping("/products/{id}/image")
  public AdminProduct image(@PathVariable UUID id, @RequestParam("file") MultipartFile file,
                            @RequestParam(value = "variants", required = false) String variants) throws IOException {
    CatalogService.ImageScope scope = CatalogService.ImageScope.parse(variants);
    if (file.isEmpty()) throw ApiException.validation("file", "file is empty");
    return catalog.setImage(id, images.save(file.getBytes(), "products"), scope);
  }

  /**
   * Creates a category; answers 201 Created with the full category (id, nameEn, nameGu, imageUrl, sortOrder, active), the same shape as
   * the admin list item, and is repeat-safe with an {@code Idempotency-Key}.
   */
  @PostMapping("/categories")
  @ResponseStatus(HttpStatus.CREATED)
  public AdminCategory createCategory(@Valid @RequestBody CategoryBody b, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
    return AdminOps.run(ops, key, "category-create", CurrentUser.id(), AdminOps.fingerprint(b),
        () -> catalog.createAdminCategory(b.nameEn(), b.nameGu(), b.sortOrder() == null ? 0 : b.sortOrder(), b.active() == null || b.active()),
        c -> c.id().toString(), ref -> catalog.adminCategory(UUID.fromString(ref)));
  }

  /** Every category including hidden ones (with active and imageUrl), in the shop order. */
  @GetMapping("/categories")
  public List<AdminCategory> allCategories() { return catalog.adminCategories(); }

  /** Deletes a category; 409 {@code CATEGORY_IN_USE} while a product or coupon refers to it, 404 when unknown; answers 204. */
  @DeleteMapping("/categories/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteCategory(@PathVariable UUID id) { catalog.deleteCategory(id); }

  /** Uploads a category picture (multipart field {@code file}) with the same rules as a product picture; returns the category. */
  @PostMapping("/categories/{id}/image")
  public AdminCategory categoryImage(@PathVariable UUID id, @RequestParam("file") MultipartFile file) throws IOException {
    if (file.isEmpty()) throw ApiException.validation("file", "file is empty");
    return catalog.setCategoryImage(id, images.save(file.getBytes(), "categories"));
  }

  /** Renames, reorders or switches a category on or off; returns the full category like the admin list item; 404 when it does not exist. */
  @PutMapping("/categories/{id}")
  public AdminCategory updateCategory(@PathVariable UUID id, @Valid @RequestBody CategoryBody b) {
    return catalog.updateCategory(id, b.nameEn(), b.nameGu(), b.sortOrder() == null ? 0 : b.sortOrder(), b.active() == null || b.active());
  }

  /** Lists all hot-sale banners, including inactive and expired ones. */
  @GetMapping("/hot-banners")
  public List<HotBanner> banners() { return catalog.adminBanners(); }

  /** Creates a hot-sale banner; answers 201 Created. */
  @PostMapping("/hot-banners")
  @ResponseStatus(HttpStatus.CREATED)
  public HotBanner createBanner(@Valid @RequestBody BannerBody b) {
    return catalog.createBanner(b.title(), b.subtitle(), b.imageUrl(), b.startAt(), b.endAt(), b.active() == null || b.active());
  }

  /** Updates a hot-sale banner; 404 when it does not exist. */
  @PutMapping("/hot-banners/{id}")
  public HotBanner updateBanner(@PathVariable UUID id, @Valid @RequestBody BannerBody b) {
    return catalog.updateBanner(id, b.title(), b.subtitle(), b.imageUrl(), b.startAt(), b.endAt(), b.active() == null || b.active());
  }

  /** Deletes a hot-sale banner; answers 204 No Content. */
  @DeleteMapping("/hot-banners/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteBanner(@PathVariable UUID id) { catalog.deleteBanner(id); }
}
