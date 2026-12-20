package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** A built-in label size is changed (what to print), saved, used, and reset to the settings it came with. */
@SuppressWarnings({"unchecked", "rawtypes"})
class LabelTemplateResetIT extends IntegrationTestBase {
  private static final String T = "/api/v1/admin/label-templates";

  @Test
  void aBuiltInSizeIsChangedAndResetToItsDefault() {
    String admin = adminToken();
    String id = jdbc.queryForObject("select id::text from label_template where built_in and width_mm = 100 and height_mm = 50 limit 1", String.class);
    Map original = get(T + "/" + id, admin).getBody();
    assertThat(original.get("builtIn")).isEqualTo(true);
    assertThat(original.get("customized")).isEqualTo(false);

    Map<String, Object> fields = new HashMap<>((Map) original.get("fields"));
    fields.put("mrp", false);
    fields.put("mobile", false);
    Map<String, Object> body = new HashMap<>(original);
    body.put("fields", fields);
    body.put("name", "Renamed");
    body.put("columns", original.get("columns"));
    var saved = call(HttpMethod.PUT, T + "/" + id, admin, body, null);
    assertThat(saved.getStatusCode()).as(String.valueOf(saved.getBody())).isEqualTo(HttpStatus.OK);
    assertThat(saved.getBody().get("name")).as("a built-in keeps its name").isEqualTo(original.get("name"));
    assertThat(saved.getBody().get("customized")).isEqualTo(true);
    assertThat(((Map) get(T + "/" + id, admin).getBody().get("fields")).get("mrp")).as("saved for the next print").isEqualTo(false);

    var reset = post(T + "/" + id + "/reset", admin, Map.of());
    assertThat(reset.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(reset.getBody().get("customized")).isEqualTo(false);
    assertThat(reset.getBody().get("fields")).isEqualTo(original.get("fields"));
    assertThat(reset.getBody().get("widthMm")).isEqualTo(original.get("widthMm"));

    Map<String, Object> own = new HashMap<>(original);
    own.put("name", "My own 100x50 " + System.nanoTime());
    var made = post(T, admin, own);
    assertThat(made.getStatusCode()).as(String.valueOf(made.getBody())).isEqualTo(HttpStatus.CREATED);
    var refused = post(T + "/" + made.getBody().get("id") + "/reset", admin, Map.of());
    assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(refused.getBody().get("code")).isEqualTo("NOT_BUILT_IN");
    assertThat(call(HttpMethod.DELETE, T + "/" + id, admin, null, null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(post(T + "/" + id + "/reset", token("cashier@vijaysupermall.local"), Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }
}
