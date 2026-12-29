package com.vijay.mall.inventory.domain;

import com.vijay.mall.common.error.ApiException;
import java.util.Locale;

/** Why stock left the shelf without a sale. */
public enum RemovalReason {
  DAMAGED("Damaged"), EXPIRED("Expired"), STOLEN("Stolen or lost"), OWN_USE("Used in the shop"), OTHER("Other");

  private final String label;

  RemovalReason(String label) { this.label = label; }

  /** The name shown in reports. */
  public String label() { return label; }

  /** The reason named {@code s} in any case; 400 for anything else. */
  public static RemovalReason parse(String s) {
    for (RemovalReason r : values()) if (s != null && r.name().equals(s.strip().toUpperCase(Locale.ROOT))) return r;
    throw ApiException.validation("reason", "must be DAMAGED, EXPIRED, STOLEN, OWN_USE or OTHER");
  }
}
