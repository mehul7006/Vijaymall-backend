package com.vijay.mall.label.app;

import com.vijay.mall.catalog.app.ImageStore;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.label.infra.LabelMarkRepository;
import com.vijay.mall.pos.app.ShopProfileService;
import com.vijay.mall.pos.app.ShopService;
import java.time.Clock;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The shop's part of a label, all from Shop settings and the shop profile, so a change there shows on the next label printed: "Repacked
 * By" (shop name and area; no area = the bill city), mobile (the shop phone), FSSAI licence and logo. Also each product's veg / non-veg mark.
 */
@Component
public class LabelShopDetails {
  /** The marks a product can carry. */
  public static final Set<String> MARKS = Set.of("VEG", "NON_VEG");

  /** What every label of one print shares. */
  public record Shop(String repackedBy, String mobile, String fssai, byte[] logo) {}

  private final RuntimeSettings settings;
  private final ShopService shop;
  private final ShopProfileService profile;
  private final ImageStore images;
  private final LabelMarkRepository marks;
  private final Clock clock;

  /** Creates the component. */
  public LabelShopDetails(RuntimeSettings settings, ShopService shop, ShopProfileService profile, ImageStore images, LabelMarkRepository marks,
                          Clock clock) {
    this.settings = settings;
    this.shop = shop;
    this.profile = profile;
    this.images = images;
    this.marks = marks;
    this.clock = clock;
  }

  /** The shop details for labels. */
  public Shop shop() {
    var s = shop.get();
    String area = s.area() == null || s.area().isBlank() ? settings.get(Settings.BILL_CITY).strip() : s.area().strip();
    String name = s.shopName() == null ? "" : s.shopName().strip();
    String repacked = (name + (area.isEmpty() || name.isEmpty() ? area : ", " + area)).toUpperCase(Locale.ROOT);
    String mobile = s.phone() == null ? "" : s.phone().strip();
    byte[] logo = null;
    try {
      String url = profile.get().logoUrl();
      logo = url == null || url.isBlank() ? null : images.read(url).orElse(null);
    } catch (RuntimeException e) {
      logo = null; // a label without the logo is better than no label
    }
    return new Shop(repacked, mobile, s.fssaiLicence() == null ? "" : s.fssaiLicence().strip(), logo);
  }

  /** The veg / non-veg marks of these products; products without one are left out. */
  public Map<UUID, String> marks(Collection<UUID> productIds) { return productIds.isEmpty() ? Map.of() : marks.find(productIds); }

  /**
   * Sets or clears ({@code NONE} or blank) a product's mark.
   *
   * @throws ApiException 400 for another value, 404 for an unknown product
   */
  public void setMark(UUID productId, String mark) {
    String m = mark == null ? "" : mark.strip().toUpperCase(Locale.ROOT);
    if (m.isEmpty() || m.equals("NONE")) {
      marks.clear(productId);
      return;
    }
    if (!MARKS.contains(m)) throw ApiException.validation("mark", "VEG, NON_VEG or NONE");
    if (!marks.set(productId, m, clock.instant())) throw ApiException.notFound("Variant");
  }
}
