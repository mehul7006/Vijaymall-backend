package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.vijay.mall.support.IntegrationTestBase;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

/** WhatsApp messages about online orders, end to end: real orders, real PostgreSQL, and a local web server in the place of Meta's. */
@SuppressWarnings({"unchecked", "rawtypes"})
class WhatsAppOrderMessagesIT extends IntegrationTestBase {
  private static final List<String> NOTIFY = List.of("orderPlaced", "orderConfirmed", "orderPacked", "orderReady", "orderOut", "orderDelivered",
      "orderCancelled", "orderReturn");
  private final List<String> sent = new CopyOnWriteArrayList<>();
  private volatile int answer = 200;
  private HttpServer meta;

  @BeforeEach
  void start() throws Exception {
    restock("Basmati Rice", 20);
    meta = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    meta.createContext("/", x -> {
      String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      boolean post = "POST".equals(x.getRequestMethod());
      if (post) sent.add(body);
      byte[] out = (answer != 200 ? "{\"error\":{\"message\":\"Template name does not exist\"}}" : post ? "{\"messages\":[{\"id\":\"wamid.1\"}]}"
          : "{\"verified_name\":\"Vijay Super Mall\",\"display_phone_number\":\"+91 98765 43210\"}").getBytes(StandardCharsets.UTF_8);
      x.sendResponseHeaders(answer, out.length);
      x.getResponseBody().write(out);
      x.close();
    });
    meta.start();
    configure(Map.of("whatsapp.apiBaseUrl", "http://127.0.0.1:" + meta.getAddress().getPort(), "whatsapp.phoneNumberId", "123456789012345",
        "whatsapp.accessToken", "test-token-value", "whatsapp.orderTemplate", "order_update"));
  }

  @AfterEach
  void stop() {
    List<Map<String, String>> off = new ArrayList<>();
    for (String n : NOTIFY) off.add(Map.of("key", "whatsapp.notify." + n, "value", ""));
    for (String k : List.of("enabled", "apiBaseUrl", "phoneNumberId", "accessToken", "orderTemplate")) off.add(Map.of("key", "whatsapp." + k, "value", ""));
    call(HttpMethod.PUT, "/api/v1/admin/config", adminToken(), Map.of("changes", off), null);
    meta.stop(0);
  }

  private void configure(Map<String, String> values) {
    var changes = values.entrySet().stream().map(e -> Map.of("key", e.getKey(), "value", e.getValue())).toList();
    var r = call(HttpMethod.PUT, "/api/v1/admin/config", adminToken(), Map.of("changes", changes), null);
    assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
  }

  private static boolean within(int seconds, BooleanSupplier done) throws InterruptedException {
    for (int i = 0; i < seconds * 5; i++) {
      if (done.getAsBoolean()) return true;
      Thread.sleep(200);
    }
    return done.getAsBoolean();
  }

  private List<Map<String, Object>> rows(String orderId) {
    return jdbc.queryForList("select * from order_message where order_id = ?::uuid order by created_at", orderId);
  }

  /** A delivery order of a new customer whose address has {@code phone}. */
  private String order(String phone) {
    String cust = token(freshEmail());
    Object pid = productByName(cust, "Basmati Rice").get("id");
    var address = post("/api/v1/me/addresses", cust, Map.of("label", "Home", "name", "Asha", "phone", phone, "line1", "12 Main Road", "area", "Station",
        "pincode", "390001", "isDefault", true)).getBody();
    var items = List.of(Map.of("productId", pid, "qty", 1));
    long total = ((Number) post("/api/v1/cart/quote", cust, Map.of("items", items, "coinMode", "NONE", "fulfilment", "DELIVERY")).getBody()
        .get("totalPaise")).longValue();
    var placed = call(HttpMethod.POST, "/api/v1/orders", cust, Map.of("items", items, "coinMode", "NONE", "fulfilment", "DELIVERY",
        "addressId", address.get("id"), "paymentMethod", "COD", "expectedTotalPaise", total), UUID.randomUUID().toString());
    assertThat(placed.getStatusCode()).as(String.valueOf(placed.getBody())).isEqualTo(HttpStatus.CREATED);
    return (String) placed.getBody().get("id");
  }

  private void status(String orderId, String s) {
    assertThat(post("/api/v1/admin/orders/" + orderId + "/status", adminToken(), Map.of("status", s)).getStatusCode()).as(s).isEqualTo(HttpStatus.OK);
  }

  @Test
  void onlyTheSwitchedOnMessagesAreSentAndEachOnce() throws Exception {
    configure(Map.of("whatsapp.notify.orderPlaced", "true", "whatsapp.notify.orderPacked", "true", "whatsapp.notify.orderDelivered", "true"));
    String id = order("9876500001");
    for (String s : List.of("CONFIRMED", "PACKED", "OUT_FOR_DELIVERY", "DELIVERED")) status(id, s);
    assertThat(within(60, () -> rows(id).stream().filter(r -> "SENT".equals(r.get("status"))).count() == 3)).as(rows(id).toString()).isTrue();
    assertThat(rows(id)).extracting(r -> r.get("event")).containsExactlyInAnyOrder("PLACED", "PACKED", "DELIVERED");
    String no = (String) rows(id).getFirst().get("order_no");
    var mine = sent.stream().filter(b -> b.contains(no)).toList();
    assertThat(mine).hasSize(3).allSatisfy(b -> assertThat(b).contains("\"to\":\"919876500001\"").contains("order_update"));
    assertThat(mine).anySatisfy(b -> assertThat(b).contains("is packed and ready to dispatch"));
  }

  @Test
  void theMasterSwitchStopsEverything() throws Exception {
    configure(Map.of("whatsapp.enabled", "false", "whatsapp.notify.orderPlaced", "true", "whatsapp.notify.orderConfirmed", "true"));
    String id = order("9876500002");
    status(id, "CONFIRMED");
    assertThat(within(8, () -> !rows(id).isEmpty())).isFalse();
    assertThat(post("/api/v1/admin/order-messages/resend", adminToken(), Map.of("ids", List.of(UUID.randomUUID()))).getBody())
        .containsEntry("code", "WHATSAPP_OFF");
  }

  @Test
  void aRefusedMessageIsShownToTheAdminAndCanBeSentAgain() throws Exception {
    answer = 400;
    configure(Map.of("whatsapp.notify.orderPlaced", "true"));
    String id = order("9876500003");
    assertThat(within(60, () -> rows(id).stream().anyMatch(r -> "FAILED".equals(r.get("status"))))).isTrue();
    Map mine = ((List<Map>) get("/api/v1/admin/order-messages", adminToken()).getBody().get("items")).stream()
        .filter(m -> id.equals(m.get("orderId"))).findFirst().orElseThrow();
    assertThat((String) mine.get("error")).contains("Template name does not exist");
    answer = 200;
    assertThat(post("/api/v1/admin/order-messages/resend", adminToken(), Map.of("ids", List.of(mine.get("id")))).getBody()).containsEntry("queued", 1);
    assertThat(within(30, () -> "SENT".equals(rows(id).getFirst().get("status")))).isTrue();
    assertThat(get("/api/v1/admin/order-messages", token("cashier@vijaysupermall.local")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(get("/api/v1/admin/order-messages?status=SIDEWAYS", adminToken()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }

  @Test
  void theTestButtonReallyAsksWhatsApp() {
    Map ok = post("/api/v1/admin/config/test/whatsapp", adminToken(), Map.of()).getBody();
    assertThat(ok).containsEntry("ok", true);
    assertThat((String) ok.get("message")).contains("Vijay Super Mall +91 98765 43210");
    assertThat(sent).isEmpty();
    Map msg = post("/api/v1/admin/config/test/whatsapp", adminToken(), Map.of("args", Map.of("mobile", "98765 00009"))).getBody();
    assertThat(msg).containsEntry("ok", true);
    assertThat(sent).singleElement().satisfies(b -> assertThat(b).contains("919876500009"));
    answer = 401;
    assertThat(post("/api/v1/admin/config/test/whatsapp", adminToken(), Map.of()).getBody()).containsEntry("ok", false);
  }
}
