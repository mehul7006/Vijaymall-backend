package com.vijay.mall.pos.api;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.common.security.StaffRight;
import com.vijay.mall.identity.domain.User;
import com.vijay.mall.identity.infra.StaffRightRepository;
import com.vijay.mall.pos.app.StaffService;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Cashier rights: the admin ticks what each cashier may do, and every cashier can read their own rights. A change works from the next request on. */
@RestController
@RequestMapping("/api/v1")
public class StaffRightController {
  /** One right that can be ticked; {@code needs} is the right it only works together with, or null. */
  @Schema(name = "StaffRightInfo")
  public record RightInfo(String key, String group, boolean builtIn, String needs) {}

  /** One cashier with the rights they have now. */
  @Schema(name = "StaffRightHolder")
  public record Holder(UUID id, String name, String email, boolean active, List<String> rights) {}

  /** Everything the rights page shows. */
  @Schema(name = "StaffRightsPage")
  public record RightsPage(List<RightInfo> rights, List<Holder> cashiers) {}

  /** The rights to give to these cashiers; every right not named is taken away. */
  @Schema(name = "StaffRightsBody")
  public record RightsBody(List<UUID> cashierIds, List<String> rights) {}

  /** The caller's rights; {@code all} for the admin, who may do everything. */
  @Schema(name = "MyStaffRights")
  public record MyRights(boolean all, List<String> rights) {}

  private final StaffRightRepository repo;
  private final StaffService staff;
  private final AuditService audit;
  private final Clock clock;

  /** Creates the controller. */
  public StaffRightController(StaffRightRepository repo, StaffService staff, AuditService audit, Clock clock) {
    this.repo = repo;
    this.staff = staff;
    this.audit = audit;
    this.clock = clock;
  }

  private static List<String> names(Set<StaffRight> s) { return s.stream().map(Enum::name).toList(); }

  /** The signed-in admin's or cashier's own rights. */
  @GetMapping("/me/staff-rights")
  public MyRights mine() { return CurrentUser.isAdmin() ? new MyRights(true, List.of()) : new MyRights(false, names(repo.of(CurrentUser.id()))); }

  /** All rights and all cashiers with what they may do; admin only. */
  @GetMapping("/admin/staff-rights")
  public RightsPage page() {
    return new RightsPage(
        Arrays.stream(StaffRight.values()).map(r -> new RightInfo(r.name(), r.group(), r.builtIn(), r.needs() == null ? null : r.needs().name())).toList(),
        staff.list().stream().map(u -> new Holder(u.id(), u.name(), u.email(), staff.isActive(u.id()), names(repo.of(u.id())))).toList());
  }

  /** Sets what the named cashiers may do, all or none of them; admin only. Answers 400 for an unknown right and 404 for someone who is not a cashier. */
  @PutMapping("/admin/staff-rights")
  @Transactional
  public RightsPage save(@RequestBody RightsBody b) {
    if (b.cashierIds() == null || b.cashierIds().isEmpty()) throw ApiException.validation("cashierIds", "choose a cashier");
    if (b.rights() == null) throw ApiException.validation("rights", "is required");
    Map<String, StaffRight> known = Arrays.stream(StaffRight.values()).collect(Collectors.toMap(Enum::name, Function.identity()));
    Set<StaffRight> picked = EnumSet.noneOf(StaffRight.class);
    for (String r : b.rights()) {
      if (r == null || !known.containsKey(r)) throw ApiException.validation("rights", "unknown right " + r);
      picked.add(known.get(r));
    }
    Set<StaffRight> next = StaffRight.effective(picked);
    Map<UUID, User> cashiers = staff.list().stream().collect(Collectors.toMap(User::id, Function.identity()));
    for (UUID id : b.cashierIds()) {
      if (id == null || !cashiers.containsKey(id)) throw ApiException.notFound("Cashier");
      Set<StaffRight> before = repo.of(id);
      repo.save(id, next, CurrentUser.id(), clock.instant());
      Set<StaffRight> given = EnumSet.copyOf(next.isEmpty() ? EnumSet.noneOf(StaffRight.class) : next);
      given.removeAll(before);
      before.removeAll(next);
      if (!given.isEmpty() || !before.isEmpty()) audit.log(CurrentUser.id(), "RIGHTS", "staff", id, "given=" + given + " taken=" + before);
    }
    return page();
  }
}
