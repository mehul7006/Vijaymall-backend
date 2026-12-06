package com.vijay.mall.pos.infra;

import com.vijay.mall.config.ConnectionTester;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * "Test" for WhatsApp bills: checks the saved settings without sending anything. Every bill message carries a link built from the public
 * address, so an empty address, or one customers cannot reach (localhost, a 192.168... address, plain http), makes every message fail.
 */
@Component
public class WhatsAppConnectionTester implements ConnectionTester {
  private final RuntimeSettings settings;

  /** Creates the tester. */
  public WhatsAppConnectionTester(RuntimeSettings settings) { this.settings = settings; }

  @Override
  public String target() { return "whatsapp"; }

  @Override
  public Result test(Map<String, String> args) {
    try {
      List<String> problems = new ArrayList<>();
      if (settings.get(Settings.WHATSAPP_PHONE_NUMBER_ID).isBlank()) problems.add("the phone number id is empty");
      if (settings.get(Settings.WHATSAPP_ACCESS_TOKEN).isBlank()) problems.add("the access token is empty");
      if (settings.get(Settings.WHATSAPP_TEMPLATE).isBlank()) problems.add("the message template name is empty");
      String base = settings.get(Settings.WHATSAPP_PUBLIC_BASE_URL).strip();
      String reach = reachability(base);
      if (reach != null) problems.add(reach);
      if (!problems.isEmpty()) return new Result(false, "Fix these before switching WhatsApp bills on: " + String.join("; ", problems) + ".");
      return new Result(true, settings.getBool(Settings.WHATSAPP_BILLS_ENABLED)
          ? "Settings look complete. Make a test bill with your own mobile number to see the message arrive."
          : "Settings look complete. Switch WhatsApp bills on to start sending.");
    } catch (RuntimeException e) {
      return new Result(false, "The WhatsApp settings could not be checked.");
    }
  }

  /** Why customers could not open links on {@code base}, or null when it looks reachable. */
  public static String reachability(String base) {
    if (base.isEmpty()) return "the public address of the shop server is empty, so the bill link cannot be made";
    URI u;
    try {
      u = URI.create(base);
    } catch (IllegalArgumentException e) {
      return "the public address is not a web address";
    }
    String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
    if (!"https".equalsIgnoreCase(u.getScheme())) return "the public address must start with https://";
    if (host.isEmpty()) return "the public address has no server name";
    if (host.equals("localhost") || host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.") || host.endsWith(".local")
        || host.matches("172\\.(1[6-9]|2\\d|3[01])\\..*") || host.equals("host.docker.internal")) {
      return "the public address " + host + " only works inside the shop; customers' phones cannot open it";
    }
    return null;
  }
}
