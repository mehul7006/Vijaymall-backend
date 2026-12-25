package com.vijay.mall.label.app;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * Where a label gets its packing date, best-before date and batch number when the print request does not give them.
 *
 * <p>{@link com.vijay.mall.label.infra.StockLabelLots} answers with the newest purchase of the variant that still has stock, so a label
 * printed for new stock carries that delivery's batch, packing date and expiry (older stock keeps its own).
 */
public interface LabelLotSource {
  /** The dates and batch of a lot; any part may be null. */
  record LotInfo(LocalDate packedOn, LocalDate bestBefore, String batchNo) {}

  /** One stock lot to print labels for: whose it is, its own price and MRP (null: the product's) and the units left. */
  record LotDetail(UUID variantId, LotInfo info, Long pricePaise, Long mrpPaise, int left) {}

  /** The details of one stock lot, or empty when there is none with this id. */
  default Optional<LotDetail> lot(UUID lotId) { return Optional.empty(); }

  /** The lot information for a variant, or empty. */
  Optional<LotInfo> lotFor(UUID variantId);
}
