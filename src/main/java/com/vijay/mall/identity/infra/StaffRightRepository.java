package com.vijay.mall.identity.infra;

import com.vijay.mall.common.security.StaffRight;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Stores which rights each cashier has ({@code staff_right}). */
@Repository
public class StaffRightRepository {
  private record Change(String added, String removed) {}

  private final JdbcClient jdbc;

  StaffRightRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  /** The rights of a cashier: the built-in ones with the admin's changes, without those whose base right is missing. */
  public Set<StaffRight> of(UUID userId) {
    Set<StaffRight> out = StaffRight.builtInRights();
    jdbc.sql("select added, removed from staff_right where user_id = :u").param("u", userId)
        .query((rs, _) -> new Change(rs.getString("added"), rs.getString("removed"))).optional().ifPresent(c -> {
          out.addAll(parse(c.added));
          out.removeAll(parse(c.removed));
        });
    return StaffRight.effective(out);
  }

  /** Makes {@code rights} exactly what the cashier may do. */
  public void save(UUID userId, Set<StaffRight> rights, UUID actor, Instant now) {
    jdbc.sql("insert into staff_right (user_id, added, removed, updated_by, updated_at) values (:u, :a, :r, :by, :now) on conflict (user_id) do update "
        + "set added = excluded.added, removed = excluded.removed, updated_by = excluded.updated_by, updated_at = excluded.updated_at")
        .param("u", userId).param("a", names(r -> rights.contains(r) && !r.builtIn())).param("r", names(r -> !rights.contains(r) && r.builtIn()))
        .param("by", actor).param("now", Timestamp.from(now)).update();
  }

  private static String names(Predicate<StaffRight> p) {
    return Arrays.stream(StaffRight.values()).filter(p).map(Enum::name).collect(Collectors.joining(" "));
  }

  private static Set<StaffRight> parse(String s) {
    Set<String> names = Set.of(s.split(" "));
    // a name an older or newer version wrote and this one does not know is skipped
    return Arrays.stream(StaffRight.values()).filter(r -> names.contains(r.name())).collect(Collectors.toCollection(() -> EnumSet.noneOf(StaffRight.class)));
  }
}
