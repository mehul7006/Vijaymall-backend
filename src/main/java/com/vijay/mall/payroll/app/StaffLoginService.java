package com.vijay.mall.payroll.app;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.pos.app.StaffService;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Joins the two staff lists into one: which salaried worker signs in at the counter with which cashier login. Only the link is kept
 * here; salary, attendance and payments never read it, so linking or unlinking a login changes no money.
 */
@Service
public class StaffLoginService {
  /** A worker and the cashier login they use. */
  @Schema(name = "PayrollStaffLogin")
  public record Link(UUID staffId, UUID userId) {}

  private final JdbcClient jdbc;
  private final StaffService cashiers;
  private final AuditService audit;

  /** Creates the service. */
  public StaffLoginService(JdbcClient jdbc, StaffService cashiers, AuditService audit) {
    this.jdbc = jdbc;
    this.cashiers = cashiers;
    this.audit = audit;
  }

  /** Every worker that has a login. */
  public List<Link> links() {
    return jdbc.sql("select id, login_user_id from payroll_staff where login_user_id is not null")
        .query((rs, i) -> new Link(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).list();
  }

  /**
   * Gives a worker a counter login, or takes the link away when {@code userId} is null (the login itself stays; block it on its own).
   *
   * @throws ApiException 404 when the worker is unknown; 400 when the user is not a cashier; 409 {@code LOGIN_LINKED} when the login
   *     already belongs to another worker
   */
  @Transactional
  public Link link(UUID actor, UUID staffId, UUID userId) {
    if (jdbc.sql("select count(*) from payroll_staff where id = :id").param("id", staffId).query(Long.class).single() == 0) {
      throw ApiException.notFound("Staff member");
    }
    if (userId != null) {
      if (cashiers.list().stream().noneMatch(u -> u.id().equals(userId))) {
        throw ApiException.validation("userId", "not a counter (cashier) login");
      }
      List<UUID> other = jdbc.sql("select id from payroll_staff where login_user_id = :u and id <> :id").param("u", userId).param("id", staffId)
          .query(UUID.class).list();
      if (!other.isEmpty()) {
        throw ApiException.conflict("LOGIN_LINKED", "This login already belongs to another staff member", Map.of("staffId", other.get(0)));
      }
    }
    jdbc.sql("update payroll_staff set login_user_id = :u where id = :id").param("u", userId).param("id", staffId).update();
    audit.log(actor, "LOGIN", "payroll_staff", staffId, userId == null ? "unlinked" : "user=" + userId);
    return new Link(staffId, userId);
  }
}
