package com.vijay.mall.pos.infra;

import com.vijay.mall.config.ConnectionTester;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import com.vijay.mall.pos.app.WhatsAppSender;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * "Test" for WhatsApp: checks that the saved settings are complete, asks WhatsApp whether the sending number and the token work and, when a
 * mobile number is given, sends a sample message to it. While bills carry a link, an empty public address, or one customers cannot reach
 * (localhost, a 192.168... address, plain http), is reported too.
 */
@Component
public class WhatsAppConnectionTester implements ConnectionTester {
  private final RuntimeSettings settings;
  private final WhatsAppSender sender;

  /** Creates the tester. */
  public WhatsAppConnectionTester(RuntimeSettings settings, WhatsAppSender sender) {
    this.settings = settings;
    this.sender = sender;
  }

  @Override
  public String target() { return "whatsapp"; }

  @Override
  public Result test(Map<String, String> args) {
    try {
      List<String> problems = new ArrayList<>();
      if (settings.get(Settings.WHATSAPP_PHONE_NUMBER_ID).isBlank()) problems.add("the phone number id is empty");
      if (settings.get(Settings.WHATSAPP_ACCESS_TOKEN).isBlank()) problems.add("the access token is empty");
      String bill = settings.get(Settings.WHATSAPP_TEMPLATE).strip();
      String order = settings.get(Settings.WHATSAPP_ORDER_TEMPLATE).strip();
      if (bill.isEmpty() && order.isEmpty()) problems.add("the bill template and the order template are both empty");
      String base = settings.get(Settings.WHATSAPP_PUBLIC_BASE_URL).strip();
      boolean link = settings.getBool(Settings.WHATSAPP_BILL_LINK);
      if (link && (!bill.isEmpty() || order.isEmpty())) {
        String reach = reachability(base);
        if (reach != null) problems.add(reach + " (or switch 'Bill message has a link' off)");
      }
      if (!problems.isEmpty()) return new Result(false, "Fix these first: " + String.join("; ", problems) + ".");
      String mobile = args.getOrDefault("mobile", "").replaceAll("[\\s-]", "").replaceFirst("^\\+91", "");
      if (!mobile.isEmpty() && !mobile.matches("[6-9]\\d{9}")) return new Result(false, "Enter a 10 digit mobile number for the test message.");
      String who = sender.checkNumber();
      if (mobile.isEmpty()) return new Result(true, "Connected to WhatsApp as " + who + ". No message was sent.");
      boolean asBill = order.isEmpty() || ("bill".equals(args.get("template")) && !bill.isEmpty());
      if (asBill) sender.sendBill(mobile, "Test", "TEST-1", "Rs 1.00", link ? base : null);
      else sender.sendTemplate(mobile, order, List.of("Test", "TEST-1", "is only a test message", "Rs 1.00"));
      return new Result(true, "Connected as " + who + ". WhatsApp accepted a test " + (asBill ? "bill" : "order") + " message for " + mobile
          + ". Check that it arrives on that phone.");
    } catch (WhatsAppSender.SendFailure e) {
      return new Result(false, e.getMessage());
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
