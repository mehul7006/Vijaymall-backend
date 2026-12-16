package com.vijay.mall.label.app;

import java.util.Optional;
import java.util.UUID;

/** A {@link LabelLotSource} that knows no lots (for tests): nothing is filled in. */
class NoLabelLots implements LabelLotSource {
  @Override public Optional<LotInfo> lotFor(UUID variantId) { return Optional.empty(); }
}
