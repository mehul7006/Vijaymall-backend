package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** One staff list: a salaried worker linked to the cashier login they use at the counter; the salary is not touched by the link. */
@SuppressWarnings({"unchecked", "rawtypes"})
class StaffLoginIT extends IntegrationTestBase {
  private static final String P = "/api/v1/admin/payroll";

  private Object worker(String admin, String name) {
    var s = post(P + "/staff", admin, Map.of("name", name, "joinedOn", "2026-06-01", "monthlySalaryPaise", 1_200_000));
    assertThat(s.getStatusCode()).as(String.valueOf(s.getBody())).isEqualTo(HttpStatus.CREATED);
    return ((Map) s.getBody().get("staff")).get("id");
  }

  private Map<String, Object> body(Object userId) {
    Map<String, Object> m = new HashMap<>();
    m.put("userId", userId);
    return m;
  }

  @Test
  void aWorkerGetsACounterLoginAndTheSalaryStaysTheSame() {
    String admin = adminToken();
    Object a = worker(admin, "Login Worker A"), b = worker(admin, "Login Worker B");
    Map before = (Map) get(P + "/staff/" + a, admin).getBody().get("staff");

    String email = "cashier-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
    var made = post("/api/v1/admin/staff", admin, Map.of("email", email, "name", "Login Worker A"));
    assertThat(made.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    Object user = made.getBody().get("id");

    var linked = call(HttpMethod.PUT, P + "/staff/" + a + "/login", admin, body(user), null);
    assertThat(linked.getStatusCode()).as(String.valueOf(linked.getBody())).isEqualTo(HttpStatus.OK);
    assertThat(getList(P + "/logins", admin)).anyMatch(l -> a.equals(l.get("staffId")) && user.equals(l.get("userId")));
    assertThat(get(P + "/staff/" + a, admin).getBody().get("staff")).isEqualTo(before);

    var twice = call(HttpMethod.PUT, P + "/staff/" + b + "/login", admin, body(user), null);
    assertThat(twice.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(twice.getBody().get("code")).isEqualTo("LOGIN_LINKED");

    Object adminId = jdbc.queryForObject("select id::text from users where role = 'ADMIN' limit 1", String.class);
    assertThat(call(HttpMethod.PUT, P + "/staff/" + b + "/login", admin, body(adminId), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(call(HttpMethod.PUT, P + "/staff/" + UUID.randomUUID() + "/login", admin, body(user), null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

    assertThat(call(HttpMethod.PUT, P + "/staff/" + a + "/login", admin, body(null), null).getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(getList(P + "/logins", admin)).noneMatch(l -> a.equals(l.get("staffId")));
    assertThat(call(HttpMethod.PUT, P + "/staff/" + b + "/login", admin, body(user), null).getStatusCode()).isEqualTo(HttpStatus.OK);

    assertThat(get(P + "/logins", token("cashier@vijaysupermall.local")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }
}
