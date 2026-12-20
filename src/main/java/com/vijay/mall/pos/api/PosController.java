package com.vijay.mall.pos.api;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.pos.app.BillWhatsAppService;
import com.vijay.mall.pos.app.PosCatalogService;
import com.vijay.mall.pos.app.PosReportService;
import com.vijay.mall.pos.app.PosReturnService;
import com.vijay.mall.pos.app.PosService;
import com.vijay.mall.pos.app.PosViews.BillView;
import com.vijay.mall.pos.app.PosViews.Cart;
import com.vijay.mall.pos.app.PosViews.DayReport;
import com.vijay.mall.pos.app.PosViews.HoldView;
import com.vijay.mall.pos.app.PosViews.Item;
import com.vijay.mall.pos.app.PosViews.Pay;
import com.vijay.mall.pos.app.PosViews.PosProduct;
import com.vijay.mall.pos.app.PosViews.ReturnInput;
import com.vijay.mall.pos.app.PosViews.ReturnLine;
import com.vijay.mall.pos.app.PosViews.SaleInput;
import com.vijay.mall.pos.app.PosViews.Scan;
import com.vijay.mall.pos.app.PosViews;
import com.vijay.mall.pos.app.ShopService;
import com.vijay.mall.pos.domain.PrintedBill;
import com.vijay.mall.pos.domain.PosRecords.ReturnRecord;
import com.vijay.mall.pos.domain.PosRecords.SaleRecord;
import com.vijay.mall.pos.domain.PosRecords.ShopSetting;
import com.vijay.mall.pos.domain.WeighedMode;
import com.vijay.mall.wallet.domain.CoinRedemption;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Shop counter endpoints. Open to CASHIER and ADMIN (see SecurityConfig). */
@RestController
@RequestMapping("/api/v1/pos")
public class PosController {
  /**
   * Request body for a basket: the items, plus optional customer mobile, coupon code and coin redemption choice. The
   * mobile is needed only to use a coupon or coins or to earn coins.
   */
  public record CartBody(@NotEmpty List<@Valid Item> items, String customerMobile, String couponCode,
                         CoinRedemption.Mode coinMode, Integer percent) {
    Cart toCart() { return new Cart(items, customerMobile, couponCode, coinMode, percent); }
  }

  /**
   * Request body for completing a bill: the basket, how it is paid, the cash handed over (for change) and an optional
   * manual discount.
   */
  public record SaleBody(@NotNull @Valid CartBody cart, List<@Valid Pay> payments,
                         @Max(value = PosViews.MAX_PAISE, message = "must be at most 100000000") Long cashTenderedPaise,
                         @Valid PosViews.ManualDiscount manualDiscount) {
    SaleInput toInput() { return new SaleInput(cart.toCart(), payments, cashTenderedPaise, manualDiscount); }
  }

  /**
   * Request body for a price preview: the same basket fields as a cart plus the optional manual discount a sale takes, so
   * the previewed total matches the sale. No reason or PIN is needed to preview.
   */
  @Schema(name = "PosQuoteBody")
  public record QuoteBody(@NotEmpty List<@Valid Item> items, String customerMobile, String couponCode,
                          CoinRedemption.Mode coinMode, Integer percent, @Valid PosViews.ManualDiscount manualDiscount) {
    Cart toCart() { return new Cart(items, customerMobile, couponCode, coinMode, percent); }
  }

  /** The shop settings the till needs, plus whether bills are rounded ({@code NONE} or {@code NEAREST_RUPEE}). */
  public record ShopView(String shopName, String address, String phone, String gstin, String stateCode, String upiId,
                         String invoicePrefix, String receiptFooter, String weighedPrefix, WeighedMode weighedMode,
                         String promise, String details, String roundOffMode, boolean autoPrintPaymentSlip, boolean whatsappBillsEnabled,
                         boolean bankRequireAccount, String shortcuts, int tileCount, List<String> pinnedProducts) {
    static ShopView of(ShopSetting s, String roundOffMode, boolean autoPrintPaymentSlip, boolean whatsappBillsEnabled, boolean bankRequireAccount,
                       String shortcuts) {
      return of(s, roundOffMode, autoPrintPaymentSlip, whatsappBillsEnabled, bankRequireAccount, shortcuts, 20, List.of());
    }

    static ShopView of(ShopSetting s, String roundOffMode, boolean autoPrintPaymentSlip, boolean whatsappBillsEnabled, boolean bankRequireAccount,
                       String shortcuts, int tileCount, List<String> pinnedProducts) {
      return new ShopView(s.shopName(), s.address(), s.phone(), s.gstin(), s.stateCode(), s.upiId(), s.invoicePrefix(),
          s.receiptFooter(), s.weighedPrefix(), s.weighedMode(), s.promise(), s.details(), roundOffMode, autoPrintPaymentSlip, whatsappBillsEnabled,
          bankRequireAccount, shortcuts, tileCount, pinnedProducts);
    }
  }

  /** Request body for parking a basket: an optional label for the cashier and the basket itself. */
  public record HoldBody(@Size(max = 60) String label, @NotNull @Valid CartBody cart) {}

  /**
   * Request body for a return against a bill: the sold lines and quantities coming back, a reason and how the refund
   * is paid out: either an explicit {@code refunds} split or a {@code refundMode} (CASH, UPI or CARD) for the whole pay-out,
   * never both.
   */
  @Schema(name = "PosReturnBody")
  public record ReturnBody(@NotEmpty(message = "choose at least one item to return") List<@Valid ReturnLine> items, @Size(max = 200) String reason, List<@Valid Pay> refunds, String refundMode) {}

  /**
   * A bill rendered as plain text for a thermal printer, with the character width it was laid out for, and the same bill as data
   * ({@code bill}) for the printed layout with MRP, savings and the GST table; null for the other receipts.
   */
  public record Receipt(int width, String text, PrintedBill bill) {
    /** A receipt that exists only as text (credit note, credit repayment, shift report). */
    public Receipt(int width, String text) { this(width, text, null); }
  }

  /** A UPI payment link (for the QR code) for an amount. */
  public record UpiLinkView(String link) {}

  private final PosCatalogService catalog;
  private final PosService pos;
  private final PosReturnService returns;
  private final PosReportService reports;
  private final ShopService shop;

  /**
   * Creates the controller.
   *
   * @param catalog counter product lookup
   * @param pos billing, holds and receipts
   * @param returns item-level returns
   * @param reports day report
   * @param shop shop settings
   */
  public PosController(PosCatalogService catalog, PosService pos, PosReturnService returns, PosReportService reports,
                       ShopService shop) {
    this.catalog = catalog;
    this.pos = pos;
    this.returns = returns;
    this.reports = reports;
    this.shop = shop;
  }

  /**
   * Returns the shop settings the till needs (name, address, GSTIN, UPI id, receipt footer, scale settings) and
   * {@code roundOffMode} ({@code NONE} or {@code NEAREST_RUPEE}, the gst.roundOff setting).
   */
  @GetMapping("/shop")
  public ShopView shop() {
    return ShopView.of(shop.get(), pos.roundOffMode(), settings == null || settings.getBool(Settings.PRINT_AUTO_SLIP),
        whatsapp != null && whatsapp.enabled(), settings == null || settings.getBool(Settings.BANK_REQUIRE_ACCOUNT),
        settings == null ? "" : settings.get(Settings.POS_SHORTCUTS), settings == null ? 20 : settings.getInt(Settings.POS_TILE_COUNT),
        settings == null ? List.of() : java.util.Arrays.stream(settings.get(Settings.POS_PINNED_PRODUCTS).split(","))
            .map(String::strip).filter(x -> !x.isEmpty()).toList());
  }

  private RuntimeSettings settings;
  private BillWhatsAppService whatsapp;

  /** Optional (plain unit tests build the controller without it): the live settings that switch automatic printing and WhatsApp bills. */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setSettings(RuntimeSettings settings) { this.settings = settings; }

  /** Optional (plain unit tests build the controller without it): sends bills on WhatsApp. */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setWhatsapp(BillWhatsAppService whatsapp) { this.whatsapp = whatsapp; }

  /** Request body to send a bill on WhatsApp: the number to send to (blank = the number on the bill) and whether to send again to a number it already reached. */
  public record WhatsAppBody(String mobile, Boolean force) {}

  /**
   * Where the bill's WhatsApp message stands: {@code enabled} (the admin's switch), and {@code status} NONE, PENDING, SENT or FAILED with the
   * number, the number of tries and the reason for a failure. The facility is sent by itself when the bill has a customer mobile number.
   */
  @GetMapping("/sales/{id}/whatsapp")
  public BillWhatsAppService.Status whatsappStatus(@PathVariable UUID id) {
    pos.get(id);
    return whatsapp == null ? new BillWhatsAppService.Status(false, "NONE", null, 0, null, null) : whatsapp.status(id);
  }

  /** Sends (or sends again) the bill on WhatsApp, to the number given or the one on the bill. Answers 409 WHATSAPP_OFF when the admin has switched it off. */
  @PostMapping("/sales/{id}/whatsapp")
  public BillWhatsAppService.Status sendWhatsapp(@PathVariable UUID id, @RequestBody(required = false) WhatsAppBody body) {
    if (whatsapp == null) throw ApiException.conflict("WHATSAPP_OFF", "Sending bills on WhatsApp is not available", java.util.Map.of());
    return whatsapp.send(CurrentUser.id(), id, body == null ? null : body.mobile(), body != null && Boolean.TRUE.equals(body.force()));
  }

  /**
   * Resolves a scanned barcode or weighed-scale label to a product, quantity and line price. Answers 404 for an
   * unknown or inactive product so the cashier can search by name, and 400 for a malformed code.
   */
  @GetMapping("/barcode/{code}")
  public Scan scan(@PathVariable String code) { return catalog.scan(code); }

  /**
   * Searches the products sellable at the counter, page by page. {@code q} matches names, and also a barcode or an item code
   * (PLU) exactly; a product with an exact barcode or code match comes first. {@code updatedSince} (ISO-8601 with Z or an offset, a zone-less date-time or a plain date, the last two read as India time) keeps only
   * products changed at or after it, for an offline till refreshing its copy.
   */
  @GetMapping("/products")
  public Page<PosProduct> products(@Parameter(schema = @Schema(maxLength = 100)) @RequestParam(required = false) String q, @RequestParam(defaultValue = "0") int page,
                                   @RequestParam(defaultValue = "20") int size,
                                   @RequestParam(required = false) Instant updatedSince) {
    return catalog.search(q, page, size, updatedSince);
  }

  /**
   * Prices a basket (discounts, GST, coins, round-off) without recording anything. An optional {@code manualDiscount} is
   * subtracted like on a sale (no PIN is needed to preview); a negative amount or one above the bill answers 400.
   */
  @PostMapping("/quote")
  public BillView quote(@Valid @RequestBody QuoteBody body) { return pos.quote(body.toCart(), body.manualDiscount()); }

  /**
   * Completes a bill (201). Requires an {@code Idempotency-Key} header: repeating the same key returns the first bill
   * instead of billing again. Takes stock, applies coins and coupon, books any credit portion and assigns the invoice
   * number. A cashier needs a manager's PIN for a manual discount above their own limit.
   */
  @PostMapping("/sales")
  @ResponseStatus(HttpStatus.CREATED)
  public SaleRecord sale(@RequestHeader("Idempotency-Key") String key, @Valid @RequestBody SaleBody body) {
    return pos.sale(CurrentUser.id(), CurrentUser.isAdmin(), key, body.toInput());
  }

  /** Finds bills by invoice number, by customer mobile, or (by default) the bills of one day, newest first. */
  @GetMapping("/sales")
  public List<SaleRecord> sales(@RequestParam(required = false) String invoiceNo, @RequestParam(required = false) String mobile,
                                @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
    return pos.search(invoiceNo, mobile, date);
  }

  /** Returns one bill with its lines, payments and returns so far. Answers 404 if it does not exist. */
  @GetMapping("/sales/{id}")
  public SaleRecord sale(@PathVariable UUID id) { return pos.get(id); }

  /** Returns the bill as printable text for the given paper width in characters. */
  @GetMapping("/sales/{id}/receipt")
  public Receipt receipt(@PathVariable UUID id, @RequestParam(defaultValue = "32") int width) {
    return new Receipt(width, pos.receipt(id, width), pos.printedBill(id));
  }

  /** Returns the credit note of a return as printable text for the given paper width (32 or 48). 404 if the return is not on this bill. */
  @GetMapping("/sales/{id}/returns/{returnId}/receipt")
  public Receipt creditNoteReceipt(@PathVariable UUID id, @PathVariable UUID returnId, @RequestParam(defaultValue = "32") int width) {
    return new Receipt(width, pos.creditNoteReceipt(id, returnId, width));
  }

  /**
   * Takes goods back against a bill (201): issues a credit note, puts stock back (or into defective stock), adjusts
   * coins and pays out the refund. Requires an {@code Idempotency-Key} header; a repeat returns the first return.
   * Cashiers may only return recent bills (else 422 {@code RETURN_NEEDS_ADMIN}); asking for more than was sold
   * answers 409 {@code RETURN_EXCEEDS_SOLD}.
   */
  @PostMapping("/sales/{id}/returns")
  @ResponseStatus(HttpStatus.CREATED)
  public ReturnRecord refund(@PathVariable UUID id, @RequestHeader("Idempotency-Key") String key,
                             @Valid @RequestBody ReturnBody body) {
    return returns.refund(CurrentUser.id(), CurrentUser.isAdmin(), id, key, new ReturnInput(body.items(), body.reason(), body.refunds(), body.refundMode()));
  }

  /**
   * Shows what a return would refund before it is made: per line the price, the coupon share and the coins/discount share that leave
   * with the units, any coupon taken back under the admin's return policy, the refund and its GST. Changes nothing.
   */
  @PostMapping("/sales/{id}/returns/preview")
  public PosReturnService.Preview previewReturn(@PathVariable UUID id, @Valid @RequestBody ReturnBody body) {
    return returns.preview(CurrentUser.isAdmin(), id, new ReturnInput(body.items(), body.reason(), body.refunds(), body.refundMode()));
  }

  /** Lists the returns already made against a bill. */
  @GetMapping("/sales/{id}/returns")
  public List<ReturnRecord> returnsOf(@PathVariable UUID id) { return returns.returnsOf(id); }

  /**
   * Builds the UPI link for a payment of {@code amountPaise}. Answers 422 {@code UPI_NOT_CONFIGURED} if the shop has
   * no UPI id.
   */
  @GetMapping("/upi-link")
  public UpiLinkView upiLink(@RequestParam long amountPaise, @RequestParam(required = false) String note) {
    return new UpiLinkView(pos.upiLink(amountPaise, note));
  }

  /** Parks a basket so the cashier can serve someone else (201). */
  @PostMapping("/holds")
  @ResponseStatus(HttpStatus.CREATED)
  public HoldView hold(@Valid @RequestBody HoldBody body) { return pos.hold(CurrentUser.id(), body.label(), body.cart().toCart()); }

  /** Lists the parked baskets, newest first. */
  @GetMapping("/holds")
  public List<HoldView> holds() { return pos.holds(); }

  /** Returns one parked basket so it can be resumed. Answers 404 if it is gone. */
  @GetMapping("/holds/{id}")
  public HoldView getHold(@PathVariable UUID id) { return pos.getHold(id); }

  /** Deletes a parked basket (204). Answers 404 if it is gone. */
  @DeleteMapping("/holds/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void discardHold(@PathVariable UUID id) { pos.discardHold(id); }

  /** Cash-up. A cashier always sees their own bills; an admin sees everyone's unless cashierId is given. */
  @GetMapping("/reports/day")
  public DayReport day(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                       @RequestParam(required = false) UUID cashierId) {
    UUID scope = CurrentUser.isAdmin() ? cashierId : CurrentUser.id();
    return reports.day(date, scope);
  }
}
