package com.vijay.mall.purchasing.app;

import com.vijay.mall.catalog.app.CatalogService;
import com.vijay.mall.common.Page;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.idem.AdminOps;
import com.vijay.mall.inventory.app.InventoryService;
import com.vijay.mall.pos.domain.InvoiceNumbers;
import com.vijay.mall.purchasing.infra.PurchaseRepository;
import com.vijay.mall.purchasing.infra.PurchaseRepository.Line;
import com.vijay.mall.purchasing.infra.PurchaseReturnRepository;
import com.vijay.mall.purchasing.infra.PurchaseReturnRepository.Amounts;
import com.vijay.mall.purchasing.infra.PurchaseReturnRepository.Settlement;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Returning goods to a supplier (a debit note). A return takes the units out of stock (reason PURCHASE_RETURN, refused when the stock is not
 * there), gets a debit note number, reduces what the shop owes (it can go negative: the supplier then owes the shop) and reverses the GST in
 * the input tax report. The value of a returned unit is its share of the line: the line's taxable value and taxes divided over paid plus free
 * units; the last unit returned takes the exact remainder, so a fully returned line gives back exactly what it cost. Freight and round-off
 * are not returned.
 */
@Service
public class PurchaseReturnService {
  /** One line to send back: the purchase line and how many units. */
  @Schema(name = "PurchaseReturnItemInput")
  public record ItemInput(@NotNull UUID purchaseItemId, @Min(1) int qty) {}

  /**
   * A return to record: the lines and why, and how the supplier settles what the return gives back beyond what is still owed on the delivery.
   * {@code settleMode} CREDIT_NOTE (the default) keeps it as credit for the next payment to this supplier; CASH, UPI, BANK and the other payment
   * modes record that the supplier paid it back now (into {@code moneyAccountId}, or the mode's default account). What the delivery still owed
   * is always reduced first.
   */
  @Schema(name = "PurchaseReturnInput")
  public record Input(@NotEmpty @Size(max = PurchaseService.MAX_LINES) List<@Valid ItemInput> items, @NotBlank @Size(max = 200) String reason,
                      @Size(max = 20) String settleMode, UUID moneyAccountId, @Size(max = 80) String reference) {
    /** A return kept as credit (the old body). */
    public Input(List<ItemInput> items, String reason) { this(items, reason, null, null, null); }
  }

  /** A returned line with the credit it gives, in paise. */
  @Schema(name = "PurchaseReturnItemView")
  public record ItemView(UUID purchaseItemId, UUID productId, String name, int qty, long taxablePaise, long cgstPaise, long sgstPaise, long igstPaise,
                         long cessPaise, long totalPaise) {}

  /**
   * A debit note. {@code totalPaise} is the credit including GST. It was settled as: {@code dueReducedPaise} taken off what the delivery still
   * owed, {@code refundedPaise} paid back by the supplier in {@code settleMode} (when that is not CREDIT_NOTE) {@code adjustedPaise} taken off
   * other unpaid bills of the same supplier (oldest first) and {@code creditKeptPaise} kept
   * as credit for the next payment to the supplier.
   */
  @Schema(name = "PurchaseReturnView")
  public record ReturnView(UUID id, UUID purchaseId, UUID supplierId, String supplierName, String invoiceNo, String noteNo, String reason,
                           long taxablePaise, long cgstPaise, long sgstPaise, long igstPaise, long cessPaise, long totalPaise, UUID createdBy,
                           Instant createdAt, List<ItemView> items, String settleMode, Long dueReducedPaise, long refundedPaise,
                           Long creditKeptPaise, long adjustedPaise) {}

  private final PurchaseRepository purchases;
  private final PurchaseReturnRepository repo;
  private final InventoryService inventory;
  private final CatalogService catalog;
  private final AuditService audit;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final AdminOps ops;

  private SupplierCreditService supplierCredit;

  /** Optional (plain unit tests run without it): a return the supplier pays back at once is recorded as a refund. */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setSupplierCredit(SupplierCreditService supplierCredit) { this.supplierCredit = supplierCredit; }

  /** Creates the service. */
  public PurchaseReturnService(PurchaseRepository purchases, PurchaseReturnRepository repo, InventoryService inventory, CatalogService catalog,
                               AuditService audit, TransactionTemplate tx, Clock clock, AdminOps ops) {
    this.purchases = purchases;
    this.repo = repo;
    this.inventory = inventory;
    this.catalog = catalog;
    this.audit = audit;
    this.tx = tx;
    this.clock = clock;
    this.ops = ops;
  }

  /**
   * Records a return against a delivery. Needs an Idempotency-Key: a repeat returns the first debit note and moves no stock.
   *
   * @throws ApiException 404 unknown delivery; 400 for a line that is not on the delivery, a repeated line or a missing reason; 422
   *     {@code RETURN_EXCEEDS_RECEIVED} for more units than were received and not yet returned; 422 {@code INSUFFICIENT_STOCK_FOR_RETURN}
   *     when the shop no longer has the units
   */
  public ReturnView create(UUID actor, String idemKey, UUID purchaseId, Input in) {
    PurchaseService.requireKey(idemKey);
    return ops.once(idemKey, "purchase-return", actor, AdminOps.fingerprint(purchaseId, in),
        () -> tx.execute(s -> doCreate(actor, idemKey, purchaseId, in, true)), v -> v.id().toString(), ref -> get(UUID.fromString(ref)));
  }

  /**
   * Records a debit note for goods that are not in stock any more (removed as damaged, or brought back by a customer), inside the caller's
   * transaction: the same rules and settlement as {@link #create}, but no stock moves.
   */
  ReturnView createWithoutStockInTx(UUID actor, String idemKey, UUID purchaseId, List<ItemInput> items, String reason) {
    return doCreate(actor, idemKey, purchaseId, new Input(items, reason), false);
  }

  private ReturnView doCreate(UUID actor, String idemKey, UUID purchaseId, Input in, boolean fromStock) {
    String reason = in.reason().strip();
    List<ItemInput> asked = in.items();
    String settleMode = in.settleMode() == null || in.settleMode().isBlank() ? SupplierCreditService.CREDIT_NOTE : in.settleMode().strip().toUpperCase(Locale.ROOT);
    boolean refundNow = !SupplierCreditService.CREDIT_NOTE.equals(settleMode);
    if (refundNow && !PurchaseService.MODES.contains(settleMode)) throw ApiException.validation("settleMode", "must be CREDIT_NOTE or " + PurchaseService.MODE_HELP);
    if (refundNow && supplierCredit == null) throw ApiException.validation("settleMode", "refunds are not available");
    var header = purchases.findForUpdate(purchaseId).orElseThrow(() -> ApiException.notFound("Purchase"));
    long dueBefore = header.duePaise();
    Map<UUID, Line> lines = new HashMap<>();
    purchases.lines(purchaseId).forEach(l -> lines.put(l.id(), l));
    Set<UUID> seen = new HashSet<>();
    for (ItemInput i : asked) {
      if (!lines.containsKey(i.purchaseItemId())) throw ApiException.validation("purchaseItemId", "not a line of this purchase");
      if (!seen.add(i.purchaseItemId())) throw ApiException.validation("items", "a line appears twice: add its quantities together");
    }
    Map<UUID, Amounts> done = repo.returnedSoFar(List.copyOf(seen));
    UUID id = UUID.randomUUID();
    Instant now = clock.instant();
    List<PurchaseReturnRepository.Item> items = new ArrayList<>();
    Amounts total = Amounts.ZERO;
    for (ItemInput i : asked) {
      Line l = lines.get(i.purchaseItemId());
      int units = l.qty() + l.freeQty();
      if (i.qty() > units - l.returnedQty()) {
        throw ApiException.unprocessable("RETURN_EXCEEDS_RECEIVED", "More units than were received and not yet returned",
            Map.of("fields", Map.of("qty", "at most " + (units - l.returnedQty())), "purchaseItemId", l.id()));
      }
      int onHand = fromStock ? inventory.quantityForUpdate(l.productId()) : i.qty();
      if (onHand < i.qty()) {
        throw ApiException.unprocessable("INSUFFICIENT_STOCK_FOR_RETURN", "The shop no longer has these units in stock",
            Map.of("fields", Map.of("qty", "only " + onHand + " in stock"), "productId", l.productId(), "onHand", onHand));
      }
      Amounts credit = credit(l, i.qty(), units, done.getOrDefault(l.id(), Amounts.ZERO));
      items.add(new PurchaseReturnRepository.Item(UUID.randomUUID(), id, l.id(), l.productId(), i.qty(), credit));
      total = total.plus(credit);
    }
    String noteNo = repo.nextNoteNo();
    repo.insert(new PurchaseReturnRepository.Return(id, purchaseId, null, null, null, noteNo, reason, total, actor, now), idemKey, items);
    for (var item : items) {
      purchases.addReturnedQty(item.purchaseItemId(), item.qty());
      if (fromStock) inventory.returnToSupplier(item.productId(), item.qty(), purchaseId, id, actor);
    }
    purchases.addReturned(purchaseId, total.totalPaise());
    // what the delivery still owed is reduced first; the rest is paid back now, or taken off the supplier's other unpaid bills and then kept
    long dueReduced = Math.max(0, Math.min(total.totalPaise(), dueBefore));
    long creditPart = total.totalPaise() - dueReduced;
    long refunded = 0;
    UUID refundId = null;
    if (refundNow && creditPart > 0) {
      var refund = supplierCredit.refundInTx(actor, header.supplierId(), new SupplierCreditService.RefundInput(creditPart, settleMode,
          in.reference() == null ? noteNo : in.reference(), null, in.moneyAccountId()), purchaseId);
      refunded = creditPart;
      refundId = refund.id();
    }
    long adjusted = !refundNow && creditPart > 0 && supplierCredit != null ? supplierCredit.payUnpaidBillsInTx(actor, header.supplierId(), id) : 0;
    repo.settle(id, new Settlement(refunded > 0 ? settleMode : SupplierCreditService.CREDIT_NOTE, dueReduced, refunded, refundId, adjusted));
    audit.log(actor, "PURCHASE_RETURN", "purchase", purchaseId, noteNo + " credit=" + total.totalPaise() + " dueReduced=" + dueReduced + (adjusted > 0 ? " otherBills=" + adjusted : "")
        + (refunded > 0 ? " refunded=" + refunded + " " + settleMode : "") + " " + reason);
    return get(id);
  }

  /** The credit for {@code qty} units of a line: a proportional share, or the exact remainder when it returns the last units. */
  static Amounts credit(Line l, int qty, int units, Amounts done) {
    if (qty == units - l.returnedQty()) {
      long taxable = l.taxablePaise() - done.taxablePaise();
      long cgst = l.cgstPaise() - done.cgstPaise();
      long sgst = l.sgstPaise() - done.sgstPaise();
      long igst = l.igstPaise() - done.igstPaise();
      long cess = l.cessPaise() - done.cessPaise();
      return new Amounts(taxable, cgst, sgst, igst, cess, taxable + cgst + sgst + igst + cess);
    }
    long taxable = share(l.taxablePaise(), qty, units);
    long cgst = share(l.cgstPaise(), qty, units);
    long sgst = share(l.sgstPaise(), qty, units);
    long igst = share(l.igstPaise(), qty, units);
    long cess = share(l.cessPaise(), qty, units);
    return new Amounts(taxable, cgst, sgst, igst, cess, taxable + cgst + sgst + igst + cess);
  }

  private static long share(long value, int qty, int units) { return BigDecimal.valueOf(value).multiply(BigDecimal.valueOf(qty)).divide(BigDecimal.valueOf(units), 0, RoundingMode.HALF_UP).longValueExact(); }

  /** One debit note; 404 when unknown. */
  public ReturnView get(UUID id) {
    return views(List.of(repo.find(id).orElseThrow(() -> ApiException.notFound("Purchase return")))).getFirst();
  }

  /** Debit notes, newest first; {@code from} and {@code to} are India dates (inclusive). */
  public Page<ReturnView> list(UUID purchaseId, UUID supplierId, LocalDate from, LocalDate to, int page, int size) {
    if (from != null && to != null && from.isAfter(to)) throw ApiException.validation("from", "must not be after to");
    var filter = new PurchaseReturnRepository.Filter(purchaseId, supplierId,
        from == null ? null : from.atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant(),
        to == null ? null : to.plusDays(1).atStartOfDay(InvoiceNumbers.SHOP_ZONE).toInstant());
    Page<PurchaseReturnRepository.Return> p = repo.page(filter, Math.max(0, page), Page.clampSize(size));
    return p.withItems(views(p.items()));
  }

  private List<ReturnView> views(List<PurchaseReturnRepository.Return> returns) {
    Map<UUID, List<PurchaseReturnRepository.Item>> items = repo.itemsOf(returns.stream().map(PurchaseReturnRepository.Return::id).toList());
    Map<UUID, String> names = catalog.names(items.values().stream().flatMap(List::stream).map(PurchaseReturnRepository.Item::productId).distinct().toList());
    Map<UUID, Settlement> settled = repo.settlementsOf(returns.stream().map(PurchaseReturnRepository.Return::id).toList());
    return returns.stream().map(r -> {
      Amounts a = r.amounts();
      Settlement s = settled.getOrDefault(r.id(), new Settlement(SupplierCreditService.CREDIT_NOTE, null, 0, null, 0));
      Long kept = s.dueReducedPaise() == null ? null : a.totalPaise() - s.dueReducedPaise() - s.refundedPaise() - s.adjustedPaise();
      List<ItemView> lines = items.getOrDefault(r.id(), List.of()).stream().map(i -> new ItemView(i.purchaseItemId(), i.productId(),
          names.getOrDefault(i.productId(), "?"), i.qty(), i.amounts().taxablePaise(), i.amounts().cgstPaise(), i.amounts().sgstPaise(),
          i.amounts().igstPaise(), i.amounts().cessPaise(), i.amounts().totalPaise())).toList();
      return new ReturnView(r.id(), r.purchaseId(), r.supplierId(), r.supplierName(), r.invoiceNo(), r.noteNo(), r.reason(), a.taxablePaise(),
          a.cgstPaise(), a.sgstPaise(), a.igstPaise(), a.cessPaise(), a.totalPaise(), r.createdBy(), r.createdAt(), lines, s.mode(),
          s.dueReducedPaise(), s.refundedPaise(), kept, s.adjustedPaise());
    }).toList();
  }
}
