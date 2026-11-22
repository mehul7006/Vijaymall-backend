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
 * Sends the bill through the WhatsApp Cloud API (Meta) as a template message. The access token and the customer's number are never logged.
 */
@Component
public class WhatsAppCloudSender implements WhatsAppSender {
  private static final Logger log = LoggerFactory.getLogger(WhatsAppCloudSender.class);
  private static final String DEFAULT_API = "https://graph.facebook.com/v21.0";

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
    String phoneId = settings.get(Settings.WHATSAPP_PHONE_NUMBER_ID).trim();
    String token = settings.get(Settings.WHATSAPP_ACCESS_TOKEN).trim();
    String template = settings.get(Settings.WHATSAPP_TEMPLATE).trim();
    if (phoneId.isEmpty() || token.isEmpty() || template.isEmpty()) {
      throw new SendFailure("WhatsApp is not set up: fill the phone number id, access token and template name in Configuration", false);
    }
    String api = settings.get(Settings.WHATSAPP_API_BASE_URL).trim();
    String base = api.isEmpty() ? DEFAULT_API : api.replaceAll("/+$", "");
    String body;
    try {
      List<Map<String, String>> params = List.of(text(shopName), text(invoiceNo), text(amount), text(link));
      body = json.writeValueAsString(Map.of("messaging_product", "whatsapp", "to", "91" + mobile, "type", "template",
          "template", Map.of("name", template, "language", Map.of("code", settings.get(Settings.WHATSAPP_LANGUAGE).trim().isEmpty() ? "en"
              : settings.get(Settings.WHATSAPP_LANGUAGE).trim()), "components", List.of(Map.of("type", "body", "parameters", params)))));
    } catch (JacksonException e) {
      throw new SendFailure("The message could not be built", false);
    }
    HttpResponse<String> res;
    try {
      HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/" + phoneId + "/messages")).timeout(Duration.ofSeconds(15))
          .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
      res = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
        JsonNode id = json.readTree(res.body()).path("messages").path(0).path("id");
        return id.isTextual() ? id.asText() : "";
      } catch (JacksonException e) {
        return "";
      }
    }
    String reason = reason(res.body());
    log.warn("WhatsApp refused the bill message status={} reason={}", status, reason);
    throw new SendFailure("WhatsApp refused the message (" + status + (reason.isEmpty() ? "" : ": " + reason) + ")", status == 429 || status / 100 == 5);
  }

  private static Map<String, String> text(String value) { return Map.of("type", "text", "text", value == null ? "" : value); }

  /** The provider's error text, cut short; the body never holds our token. */
  private String reason(String body) {
    try {
      String m = json.readTree(body).path("error").path("message").asText("");
      return m.length() > 150 ? m.substring(0, 150) : m;
    } catch (JacksonException e) {
      return "";
    }
  }
}
