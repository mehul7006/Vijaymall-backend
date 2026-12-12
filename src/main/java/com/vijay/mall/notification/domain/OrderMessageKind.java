package com.vijay.mall.notification.domain;

import com.vijay.mall.config.Settings;
import java.util.Optional;

/**
 * The WhatsApp messages about an online order. Each has its own switch on the admin's page and a text in English and Gujarati that fills the
 * third value of the order template ("Your order VSM-1042 (text).").
 */
public enum OrderMessageKind {
  PLACED(Settings.WHATSAPP_NOTIFY_PLACED, "has been placed", "મળી ગયો છે"),
  CONFIRMED(Settings.WHATSAPP_NOTIFY_CONFIRMED, "is confirmed", "કન્ફર્મ થયો છે"),
  PACKED(Settings.WHATSAPP_NOTIFY_PACKED, "is packed and ready to dispatch", "પેક થઈ ગયો છે અને મોકલવા માટે તૈયાર છે"),
  READY_FOR_PICKUP(Settings.WHATSAPP_NOTIFY_READY, "is ready for pickup", "લઈ જવા માટે તૈયાર છે"),
  OUT_FOR_DELIVERY(Settings.WHATSAPP_NOTIFY_OUT, "is out for delivery", "ડિલિવરી માટે નીકળી ગયો છે"),
  DELIVERED(Settings.WHATSAPP_NOTIFY_DELIVERED, "has been delivered", "પહોંચાડી દીધો છે"),
  PICKED_UP(Settings.WHATSAPP_NOTIFY_DELIVERED, "has been picked up", "આપી દીધો છે"),
  CANCELLED(Settings.WHATSAPP_NOTIFY_CANCELLED, "has been cancelled", "રદ થયો છે"),
  RETURNED(Settings.WHATSAPP_NOTIFY_RETURN, "has a return accepted", "નું રિટર્ન સ્વીકારાયું છે");

  /** The admin's switch for this message. */
  public final Settings.Def flag;
  private final String en;
  private final String gu;

  OrderMessageKind(Settings.Def flag, String en, String gu) {
    this.flag = flag;
    this.en = en;
    this.gu = gu;
  }

  /** The text in the language of the template; everything but Gujarati gets English. */
  public String text(String language) { return isGujarati(language) ? gu : en; }

  /** Whether a template language code such as {@code gu} or {@code gu_IN} is Gujarati. */
  public static boolean isGujarati(String language) { return language != null && language.strip().toLowerCase().startsWith("gu"); }

  /** The message for an order status, if customers are told about it. */
  public static Optional<OrderMessageKind> ofStatus(String status) {
    return switch (status) {
      case "PLACED" -> Optional.of(PLACED);
      case "CONFIRMED" -> Optional.of(CONFIRMED);
      case "PACKED" -> Optional.of(PACKED);
      case "READY_FOR_PICKUP" -> Optional.of(READY_FOR_PICKUP);
      case "OUT_FOR_DELIVERY" -> Optional.of(OUT_FOR_DELIVERY);
      case "DELIVERED" -> Optional.of(DELIVERED);
      case "PICKED_UP" -> Optional.of(PICKED_UP);
      case "CANCELLED" -> Optional.of(CANCELLED);
      default -> Optional.empty();
    };
  }
}
