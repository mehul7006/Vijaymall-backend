package com.vijay.mall.purchasing.app;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.idem.AdminOps;
import com.vijay.mall.inventory.app.SupplierReturns;
import com.vijay.mall.inventory.domain.LotAllocator;
import com.vijay.mall.inventory.infra.DefectiveRepository;
import com.vijay.mall.purchasing.app.PurchaseReturnService.ItemInput;
import com.vijay.mall.purchasing.app.PurchaseReturnService.ReturnView;
import com.vijay.mall.purchasing.infra.DamagedGoodsRepository;
import com.vijay.mall.purchasing.infra.DamagedGoodsRepository.Removal;
import com.vijay.mall.purchasing.infra.DamagedGoodsRepository.Taken;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sends goods back to the supplier that are no longer in stock: removed as damaged or expired, or brought back damaged by a customer. The
 * debit note is made on the purchase bill the goods came from and their cost stops being a loss of the shop. The shelf stock does not change.
 */
@Service
public class DamagedReturnService implements SupplierReturns {
  private final DamagedGoodsRepository repo;
  private final PurchaseReturnService returns;
  private final AdminOps ops;
  private final TransactionTemplate tx;
  private final Clock clock;

  /** Creates the service. */
  public DamagedReturnService(DamagedGoodsRepository repo, PurchaseReturnService returns, AdminOps ops, TransactionTemplate tx, Clock clock) {
    this.repo = repo;
    this.returns = returns;
    this.ops = ops;
    this.tx = tx;
    this.clock = clock;
  }

  /** One allocation's share of a return. */
  private record Part(Taken from, int qty) {}

  /**
   * Sends {@code qty} units of a removal to the supplier. Needs an Idempotency-Key: a repeat returns the first debit note.
   *
   * @throws ApiException 404 unknown removal; 400 more than is left of it; 422 {@code NO_PURCHASE_BILL} when the batch did not come from a
   *     purchase; 422 {@code RETURN_EXCEEDS_RECEIVED} when the bill has fewer units left to return
   */
  public ReturnView sendRemoval(UUID actor, String idemKey, UUID removalId, int qty) {
    PurchaseService.requireKey(idemKey);
    return ops.once(idemKey, "removal-supplier-return", actor, AdminOps.fingerprint(removalId, qty),
        () -> tx.execute(s -> doRemoval(actor, idemKey, removalId, qty)), v -> v.id().toString(), ref -> returns.get(UUID.fromString(ref)));
  }

  private ReturnView doRemoval(UUID actor, String idemKey, UUID removalId, int qty) {
    Removal s = repo.lockRemoval(removalId).orElseThrow(() -> ApiException.notFound("Removed stock"));
    int left = s.qty() - s.returnedQty();
    if (qty < 1 || qty > left) throw ApiException.validation("qty", left == 0 ? "all of it already went to the supplier" : "must be 1 to " + left);
    if (s.purchaseItemId() == null) {
      throw ApiException.unprocessable("NO_PURCHASE_BILL", "This batch was not entered with a purchase bill, so there is no supplier to return it to", Map.of());
    }
    // the debit note checks what the bill can still take back
    ReturnView note = returns.createWithoutStockInTx(actor, idemKey, s.purchaseId(), List.of(new ItemInput(s.purchaseItemId(), qty)),
        "Damaged or expired stock sent back");
    int todo = qty;
    long cost = 0;
    for (Taken t : repo.takenByRemoval(s)) {
      if (todo == 0) break;
      int n = Math.min(todo, t.qty() - t.returnedQty());
      cost += move(new Part(t, n), note.id());
      todo -= n;
    }
    if (todo > 0) throw new IllegalStateException("removal " + removalId + " has no stock record for " + todo + " units");
    repo.markRemoval(removalId, qty, cost, note.noteNo());
    return note;
  }

  private long move(Part p, UUID noteId) {
    Taken t = p.from();
    long cost = LotAllocator.returnedCost(t.costPaise(), t.qty(), t.returnedQty(), p.qty());
    repo.moveToSupplier(t, p.qty(), cost, noteId, clock.instant());
    return cost;
  }

  @Override
  public String sendDefective(UUID actor, DefectiveRepository.Row batch) {
    if (batch.refId() == null) return "";
    int todo = batch.qty();
    Map<UUID, List<Part>> byPurchase = new LinkedHashMap<>();
    Map<UUID, Integer> lineLeft = new LinkedHashMap<>();
    for (Taken t : repo.takenByCustomerReturn(batch.refId(), batch.productId())) {
      if (todo == 0) break;
      int n = Math.min(todo, Math.min(t.qty() - t.returnedQty(), lineLeft.getOrDefault(t.purchaseItemId(), t.lineLeft())));
      if (n <= 0) continue;
      lineLeft.put(t.purchaseItemId(), lineLeft.getOrDefault(t.purchaseItemId(), t.lineLeft()) - n);
      byPurchase.computeIfAbsent(t.purchaseId(), k -> new ArrayList<>()).add(new Part(t, n));
      todo -= n;
    }
    // all or nothing: a debit note for only some of the goods would be easy to overlook
    if (todo > 0) return "";
    List<String> notes = new ArrayList<>();
    byPurchase.forEach((purchaseId, parts) -> {
      Map<UUID, Integer> lines = new LinkedHashMap<>();
      parts.forEach(p -> lines.merge(p.from().purchaseItemId(), p.qty(), Integer::sum));
      ReturnView note = returns.createWithoutStockInTx(actor, "defective-" + batch.id() + "-" + notes.size(), purchaseId,
          lines.entrySet().stream().map(e -> new ItemInput(e.getKey(), e.getValue())).toList(), "Damaged goods brought back by a customer");
      parts.forEach(p -> move(p, note.id()));
      notes.add(note.noteNo());
    });
    return String.join(", ", notes);
  }
}
