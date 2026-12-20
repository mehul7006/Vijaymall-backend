package com.vijay.mall.payroll.api;

import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.payroll.app.StaffLoginService;
import com.vijay.mall.payroll.app.StaffLoginService.Link;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Admin only (everything under /admin): which salaried worker signs in at the counter with which cashier login. */
@RestController
@RequestMapping("/api/v1/admin/payroll")
public class StaffLoginController {
  /** Request body: the cashier login to link, or null to take the link away. */
  @Schema(name = "PayrollStaffLoginBody")
  public record LoginBody(UUID userId) {}

  private final StaffLoginService logins;

  /** Creates the controller. */
  public StaffLoginController(StaffLoginService logins) { this.logins = logins; }

  /** Every worker that has a counter login. */
  @GetMapping("/logins")
  public List<Link> logins() { return logins.links(); }

  /** Links a worker to a cashier login (or unlinks with a null user); 409 {@code LOGIN_LINKED} when another worker has it. */
  @PutMapping("/staff/{id}/login")
  public Link link(@PathVariable UUID id, @RequestBody LoginBody b) { return logins.link(CurrentUser.id(), id, b == null ? null : b.userId()); }
}
