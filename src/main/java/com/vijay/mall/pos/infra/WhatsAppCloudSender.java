package com.vijay.mall.pos.infra;

import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.pos.app.WhatsAppSender;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends messages through the WhatsApp Cloud API (Meta) as approved templates. The access token and the customer's number are never logged.
 */
@Component
public class WhatsAppCloudSender implements WhatsAppSender {
  private static final Logger log = LoggerFactory.getLogger(WhatsAppCloudSender.class);
  private static final String DEFAULT_API = "https://graph.facebook.com/v27.0"; // Meta switches v21.0 off on 21 January 2027

  private final RuntimeSettings settings;
  private final JsonMapper json;
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).version(HttpClient.Version.HTTP_1_1).build();

  /** Creates the sender with the live settings and a JSON mapper (wired by Spring). */
  public WhatsAppCloudSender(RuntimeSettings settings, JsonMapper json) {
    this.settings = settings;
    this.json = json;
  }

  @Override
  public String sendBill(String mobile, String shopName, String invoiceNo, String amount, String link) throws SendFailure {
    return sendTemplate(mobile, settings.get(Settings.WHATSAPP_TEMPLATE).trim(),
        link == null ? List.of(shopName, invoiceNo, amount) : List.of(shopName, invoiceNo, amount, link));
  }

  @Override
  public String sendTemplate(String mobile, String template, List<String> values) throws SendFailure {
    String phoneId = settings.get(Settings.WHATSAPP_PHONE_NUMBER_ID).trim();
    String token = settings.get(Settings.WHATSAPP_ACCESS_TOKEN).trim();
    if (phoneId.isEmpty() || token.isEmpty() || template.isEmpty()) {
      throw new SendFailure("WhatsApp is not set up: fill the phone number id, access token and template name in Configuration", false);
    }
    String body;
    try {
      List<Map<String, String>> params = values.stream().map(WhatsAppCloudSender::text).toList();
      body = json.writeValueAsString(Map.of("messaging_product", "whatsapp", "to", "91" + mobile, "type", "template",
          "template", Map.of("name", template, "language", Map.of("code", settings.get(Settings.WHATSAPP_LANGUAGE).trim().isEmpty() ? "en"
              : settings.get(Settings.WHATSAPP_LANGUAGE).trim()), "components", List.of(Map.of("type", "body", "parameters", params)))));
    } catch (JacksonException e) {
      throw new SendFailure("The message could not be built", false);
    }
    JsonNode id = call(phoneId + "/messages", token, body).path("messages").path(0).path("id");
    return id.asString("");
  }

  @Override
  public String checkNumber() throws SendFailure {
    JsonNode n = call(settings.get(Settings.WHATSAPP_PHONE_NUMBER_ID).trim() + "?fields=verified_name,display_phone_number",
        settings.get(Settings.WHATSAPP_ACCESS_TOKEN).trim(), null);
    String who = (n.path("verified_name").asString("") + " " + n.path("display_phone_number").asString("")).strip();
    if (who.isEmpty()) throw new SendFailure("The phone number id does not belong to a WhatsApp number", false);
    return who;
  }

  /** One call: POST of {@code body}, or GET when it is null. The answer, or an empty node when a success could not be read. */
  private JsonNode call(String path, String token, String body) throws SendFailure {
    String api = settings.get(Settings.WHATSAPP_API_BASE_URL).trim();
    String base = api.isEmpty() ? DEFAULT_API : api.replaceAll("/+$", "");
    HttpResponse<String> res;
    try {
      HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/" + path)).timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + token);
      if (body == null) b.GET();
      else b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
      res = client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (IOException e) {
      log.warn("WhatsApp not reachable: {}", e.getClass().getSimpleName());
      throw new SendFailure("WhatsApp could not be reached", true);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SendFailure("Sending was interrupted", true);
    } catch (IllegalArgumentException e) {
      throw new SendFailure("The WhatsApp address in Configuration is not valid", false);
    }
    int status = res.statusCode();
    if (status / 100 == 2) {
      try {
        return json.readTree(res.body());
      } catch (JacksonException e) {
        return json.createObjectNode();
      }
    }
    String reason = reason(res.body());
    log.warn("WhatsApp refused the request status={} reason={}", status, reason);
    throw new SendFailure("WhatsApp refused the request (" + status + (reason.isEmpty() ? "" : ": " + reason) + ")", status == 429 || status / 100 == 5);
  }

  /** A template value on one line and never empty: WhatsApp refuses the whole message otherwise. */
  static Map<String, String> text(String value) {
    String v = value == null ? "" : value.replaceAll("\\s+", " ").strip();
    return Map.of("type", "text", "text", v.isEmpty() ? "-" : v);
  }

  /** The provider's error text, cut short; the body never holds our token. */
  private String reason(String body) {
    try {
      String m = json.readTree(body).path("error").path("message").asString("");
      return m.length() > 150 ? m.substring(0, 150) : m;
    } catch (JacksonException e) {
      return "";
    }
  }
}
