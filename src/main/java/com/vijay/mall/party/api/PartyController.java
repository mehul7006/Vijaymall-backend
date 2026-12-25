package com.vijay.mall.party.api;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.common.security.StaffRight;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.party.app.PartyService;
import com.vijay.mall.party.infra.PartyRepository.PendingBill;
import com.vijay.mall.party.infra.PartyRepository.Totals;
import com.vijay.mall.payment.app.MoneyAccountService;
import com.vijay.mall.pos.app.ShopService;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Customer and supplier accounts, open to ADMIN and CASHIER (see SecurityConfig). A cashier may open accounts and receive money; paying out,
 * opening balances, corrections and cancelling are the admin's.
 */
@RestController
@RequestMapping("/api/v1/admin/parties")
public class PartyController {
  /** A customer's name and address. */
  public record CustomerBody(String name, String address) {}

  /** An amount with the side it goes on (DEBTOR: the party has to pay more) and, for a correction, the reason. */
  public record AmountBody(long amountPaise, String side, String reason) {}

  /** Why a voucher is cancelled. */
  @io.swagger.v3.oas.annotations.media.Schema(name = "PartyVoucherCancelBody")
  public record CancelBody(String reason) {}

  /** A cash, bank, UPI or card account money can go through; without its balance, so counter staff may see it. */
  @io.swagger.v3.oas.annotations.media.Schema(name = "StaffMoneyAccount")
  public record AccountChoice(UUID id, String name, String kind, String provider, String identifier, boolean active) {}

  /** What the purchase, expense and account forms need to know. */
  @io.swagger.v3.oas.annotations.media.Schema(name = "StaffFormSetup")
  public record Setup(List<AccountChoice> accounts, String stateCode, String gstMode, boolean expiryRequired, boolean sellingPriceRequired,
                      boolean supplierDetailsRequired) {}

  private final PartyService parties;
  private final MoneyAccountService accounts;
  private final ShopService shop;
  private final RuntimeSettings settings;

  /** Creates the controller. */
  public PartyController(PartyService parties, MoneyAccountService accounts, ShopService shop, RuntimeSettings settings) {
    this.parties = parties;
    this.accounts = accounts;
    this.shop = shop;
    this.settings = settings;
  }

  /** The active money accounts and the shop's rules for the forms counter staff fill in. */
  @GetMapping("/setup")
  public Setup setup() {
    List<AccountChoice> choices = accounts.list(null, true, null, 0, 50).items().stream()
        .map(a -> new AccountChoice(a.id(), a.name(), a.kind(), a.provider(), a.identifier(), a.active())).toList();
    return new Setup(choices, shop.get().stateCode(), settings.get(Settings.PURCHASE_GST_MODE), settings.getBool(Settings.PURCHASE_EXPIRY_REQUIRED),
        settings.getBool(Settings.PURCHASE_PRICE_REQUIRED), settings.getBool(Settings.SUPPLIER_DETAILS_REQUIRED));
  }

  /** Accounts; type CUSTOMER or SUPPLIER, standing DEBTOR, CREDITOR or ADVANCE, q part of the name, mobile or GSTIN; all optional. */
  @GetMapping
  public Page<PartyService.PartyView> list(@RequestParam(required = false) String type, @RequestParam(required = false) String standing,
                                           @RequestParam(required = false) String q, @RequestParam(defaultValue = "0") int page,
                                           @RequestParam(defaultValue = "20") int size) {
    return parties.list(type, standing, q, page, size);
  }

  /** What all debtors have to pay and all creditors have to get. */
  @GetMapping("/totals")
  public Totals totals(@RequestParam(required = false) String type) { return parties.totals(type); }

  /** Every pending bill, of customers, suppliers or both. */
  @GetMapping("/pending-bills")
  public List<PendingBill> pending(@RequestParam(required = false) String type) { return parties.pending(type, null); }

  /** Receipts and payments of a period (default today) with totals per mode. */
  @GetMapping("/daily")
  public PartyService.Daily daily(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    return parties.daily(from, to);
  }

  /** Opens an account; type is CUSTOMER or SUPPLIER. 409 when the mobile number or GSTIN is already used. */
  @PostMapping("/{type:CUSTOMER|SUPPLIER}")
  @ResponseStatus(HttpStatus.CREATED)
  public PartyService.PartyView create(@PathVariable String type, @RequestBody PartyService.AccountInput body,
                                       @RequestHeader(value = "Idempotency-Key", required = false) String key) {
    return parties.create(CurrentUser.id(), CurrentUser.can(StaffRight.ACCOUNT_CORRECT), key, type, body);
  }

  /** One account with its balance. */
  @GetMapping("/{type:CUSTOMER|SUPPLIER}/{id}")
  public PartyService.PartyView get(@PathVariable String type, @PathVariable UUID id) { return parties.get(type, id); }

  /** Changes a customer's name and address. */
  @PutMapping("/CUSTOMER/{id}")
  public PartyService.PartyView update(@PathVariable UUID id, @RequestBody CustomerBody body) {
    return parties.updateCustomer(CurrentUser.id(), id, body.name(), body.address());
  }

  /** The party's account with a running balance; from and to are India dates (default the last 12 months). */
  @GetMapping("/{type:CUSTOMER|SUPPLIER}/{id}/ledger")
  public PartyService.Ledger ledger(@PathVariable String type, @PathVariable UUID id,
                                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
    return parties.ledger(type, id, from, to);
  }

  /** The party's pending bills, oldest first. */
  @GetMapping("/{type:CUSTOMER|SUPPLIER}/{id}/pending-bills")
  public List<PendingBill> pendingOf(@PathVariable String type, @PathVariable UUID id) { return parties.pending(type, id); }

  /** Enters the opening balance of an old account; admin only. */
  @PostMapping("/{type:CUSTOMER|SUPPLIER}/{id}/opening")
  public PartyService.PartyView opening(@PathVariable String type, @PathVariable UUID id, @RequestBody AmountBody body) {
    return parties.setOpening(CurrentUser.id(), type, id, body.amountPaise(), body.side());
  }

  /** Corrects a balance without money; admin only, with a reason. */
  @PostMapping("/{type:CUSTOMER|SUPPLIER}/{id}/adjust")
  public PartyService.PartyView adjust(@PathVariable String type, @PathVariable UUID id, @RequestBody AmountBody body, @RequestHeader("Idempotency-Key") String key) {
    return parties.adjust(CurrentUser.id(), key, type, id, body.amountPaise(), body.side(), body.reason());
  }

  /** Records money received or paid. 409 EXCEEDS_BALANCE asks for confirmExcess; 403 ADMIN_ONLY when a cashier pays out. */
  @PostMapping("/vouchers")
  @ResponseStatus(HttpStatus.CREATED)
  public PartyService.VoucherView record(@RequestHeader("Idempotency-Key") String key, @RequestBody PartyService.VoucherInput body) {
    return parties.record(CurrentUser.id(), CurrentUser.can(StaffRight.PAY_MONEY), key, body);
  }

  /** One voucher with the bills it paid. */
  @GetMapping("/vouchers/{id}")
  public PartyService.VoucherView voucher(@PathVariable UUID id) { return parties.voucher(id); }

  /** The voucher as text for the receipt printer (width 32 or 48). */
  @GetMapping("/vouchers/{id}/receipt")
  public Map<String, Object> print(@PathVariable UUID id, @RequestParam(defaultValue = "32") int width) {
    return Map.of("width", width, "text", parties.print(id, width));
  }

  /** Cancels a voucher by an opposite entry; admin only, with a reason. */
  @PostMapping("/vouchers/{id}/cancel")
  public PartyService.VoucherView cancel(@PathVariable UUID id, @RequestBody CancelBody body) { return parties.cancel(CurrentUser.id(), id, body.reason()); }
}
