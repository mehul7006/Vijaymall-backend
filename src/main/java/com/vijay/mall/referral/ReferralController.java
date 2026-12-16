package com.vijay.mall.referral;

import com.vijay.mall.common.security.CurrentUser;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Refer and earn: the customer's code and friend's code, and the admin's settings and list. */
@RestController
public class ReferralController {
  /** A friend's code typed by a new customer. */
  public record ApplyBody(@NotBlank @Size(max = 20) String code, @Size(max = 10) String source) {}

  private final ReferralService referrals;

  /** Creates the controller. */
  public ReferralController(ReferralService referrals) { this.referrals = referrals; }

  /** The customer's own code, the current rewards and how their referrals went; {@code enabled=false} when the program is off. */
  @GetMapping("/api/v1/referral")
  public ReferralService.MyReferral mine() { return referrals.mine(CurrentUser.id()); }

  /** Enters a friend's code (once, soon after joining, before the first order). */
  @PostMapping("/api/v1/referral/apply")
  public ReferralService.MyReferral apply(@jakarta.validation.Valid @RequestBody ApplyBody body) {
    return referrals.apply(CurrentUser.id(), body.code(), body.source());
  }

  /** The admin's settings. */
  @GetMapping("/api/v1/admin/referral/settings")
  public ReferralService.ReferralSettings settings() { return referrals.settings(); }

  /** Saves the admin's settings: on/off and the coins. */
  @PutMapping("/api/v1/admin/referral/settings")
  public ReferralService.ReferralSettings save(@RequestBody ReferralService.ReferralSettings s) { return referrals.save(s, CurrentUser.id()); }

  /** The newest 200 referrals. */
  @GetMapping("/api/v1/admin/referral/list")
  public List<ReferralService.ReferralRow> list() { return referrals.recent(); }
}
