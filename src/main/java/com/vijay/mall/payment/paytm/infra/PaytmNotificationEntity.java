package com.vijay.mall.payment.paytm.infra;

import com.vijay.mall.common.persistence.BaseEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** Row of {@code paytm_notification}: one notification Paytm sent, as received, with what we did with it. */
@Entity
@Table(name = "paytm_notification")
public class PaytmNotificationEntity extends BaseEntity {
  /** SHA-256 of the raw body; unique, so a repeated delivery is recognised. */
  public String eventKey;
  /** PAYMENT_STATUS, REFUND, REFUND_ARN, PAYMENT_ARN, DISPUTE or OTHER. */
  public String kind;
  /** Paytm's order id (for a machine payment: our payment id without dashes). */
  public String orderId;
  /** Paytm's transaction id. */
  public String txnId;
  /** Paytm's status text, as sent. */
  public String status;
  /** The amount in paise when the notification carried a readable one. */
  public Long amountPaise;
  /** True when the checksum matched. */
  public boolean verified;
  /** What we did: NONE, RECHECKED, RECORDED, REFUND_ISSUED, REFUND_FAILED_NOTED, UNMATCHED or IGNORED. */
  public String applied;
  /** What the notification was linked to: TERMINAL_PAYMENT or REFUND. */
  public String linkedType;
  /** The id of that. */
  public UUID linkedId;
  /** The body as received (cut to 16 000 characters). */
  public String raw;
  /** When it arrived. */
  public Instant receivedAt;

  /** For JPA. */
  protected PaytmNotificationEntity() {}

  /** A new row with a fresh id. */
  public static PaytmNotificationEntity create() {
    PaytmNotificationEntity e = new PaytmNotificationEntity();
    e.id = UUID.randomUUID();
    return e;
  }
}
