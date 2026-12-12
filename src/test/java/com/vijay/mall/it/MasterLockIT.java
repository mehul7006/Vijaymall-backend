package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The master password lock, and the version and update endpoints, on a server whose installer set a master password. */
@SuppressWarnings({"unchecked", "rawtypes"})
class MasterLockIT extends IntegrationTestBase {
  /** "Installer-Pass-1" as hashed by the installer's setup-server.ps1: proves that Windows and Java agree on the form. */
  private static final String HASH = "pbkdf2:600000:OSz5CxC+SnJLzAhsnjgjmA==:EwgOl2tZojJUG5tbTNmTvl/VMjoGcSN8Q679WIr8N1Y=";

  @DynamicPropertySource
  static void installed(DynamicPropertyRegistry r) { r.add("app.master-password-hash", () -> HASH); }

  private ResponseEntity<Map> config(HttpMethod m, String admin, String master, Object body) {
    var spec = client().method(m).uri("/api/v1/admin/config").headers(h -> {
      h.setBearerAuth(admin);
      if (master != null) h.set("X-Master-Token", master);
    });
    return (body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON).body(body)).retrieve().toEntity(Map.class);
  }

  private static Map changes(String key, String value) { return Map.of("changes", List.of(Map.of("key", key, "value", value))); }

  private static List<String> keys(Map view) {
    return ((List<Map>) view.get("groups")).stream().flatMap(g -> ((List<Map>) g.get("items")).stream()).map(i -> (String) i.get("key")).toList();
  }

  @Test
  void sensitiveSettingsNeedTheMasterPassword() {
    String admin = adminToken();
    assertThat(get("/api/v1/admin/master", admin).getBody()).containsEntry("configured", true).containsEntry("open", false);
    var locked = config(HttpMethod.GET, admin, null, null).getBody();
    assertThat(locked).containsEntry("locked", true);
    assertThat(keys(locked)).contains("whatsapp.enabled", "gst.roundOff")
        .doesNotContain("whatsapp.accessToken", "paytm.mid", "razorpay.keySecret", "update.repository");

    var refused = config(HttpMethod.PUT, admin, null, changes("update.repository", "shop/releases"));
    assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(refused.getBody()).containsEntry("code", "MASTER_LOCKED");
    // everyday settings still work
    assertThat(config(HttpMethod.PUT, admin, null, changes("whatsapp.notify.orderPlaced", "")).getStatusCode()).isEqualTo(HttpStatus.OK);

    var wrong = post("/api/v1/admin/master/unlock", admin, Map.of("password", "nope nope"));
    assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(wrong.getBody()).containsEntry("code", "MASTER_WRONG");
    String token = (String) post("/api/v1/admin/master/unlock", admin, Map.of("password", "Installer-Pass-1")).getBody().get("token");
    assertThat(keys(config(HttpMethod.GET, admin, token, null).getBody())).contains("whatsapp.accessToken", "paytm.mid", "update.repository");
    assertThat(config(HttpMethod.PUT, admin, token, changes("update.repository", "not a repo")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(config(HttpMethod.GET, token("cashier@vijaysupermall.local"), token, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void versionIsPublicAndUpdatesAreForTheAdmin() {
    assertThat(get("/api/v1/public/version", null).getBody()).containsKey("version");
    assertThat(get("/api/v1/public/update", null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(get("/api/v1/public/update/setup", null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(get("/api/v1/admin/updates", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    assertThat(get("/api/v1/admin/updates", token("cashier@vijaysupermall.local")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(get("/api/v1/admin/updates", adminToken()).getBody()).containsEntry("state", "IDLE").containsEntry("canInstall", false);
    assertThat(post("/api/v1/admin/updates/install", adminToken(), Map.of()).getBody()).containsEntry("code", "UPDATE_NOT_SUPPORTED");
  }
}
