package com.vijay.mall.common.security;

import com.vijay.mall.common.error.ApiException;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

/** Reads the signed-in user from the JWT of the current request. */
public final class CurrentUser {
  private CurrentUser() {}

  private static Jwt jwt() {
    Authentication a = SecurityContextHolder.getContext().getAuthentication();
    if (a == null || !(a.getPrincipal() instanceof Jwt jwt)) throw ApiException.unauthenticated();
    return jwt;
  }

  /** The signed-in user's id (the token subject); throws {@code 401 UNAUTHENTICATED} when there is no token. */
  public static UUID id() { return UUID.fromString(jwt().getSubject()); }

  /** Prefix of the authorities that stand for a cashier's {@link StaffRight}s. */
  static final String RIGHT = "RIGHT_";

  /** Whether the caller may do this: the admin always, a cashier when the admin ticked it. */
  public static boolean can(StaffRight right) {
    return isAdmin() || SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream().anyMatch(a -> (RIGHT + right.name()).equals(a.getAuthority()));
  }

  /** Whether the token's role is {@code ADMIN}; a cashier is not an admin. */
  public static boolean isAdmin() { return "ADMIN".equals(jwt().getClaimAsString("role")); }
}
