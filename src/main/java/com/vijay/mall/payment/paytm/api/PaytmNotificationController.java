package com.vijay.mall.payment.paytm.api;

import com.vijay.mall.common.Page;
import com.vijay.mall.payment.paytm.app.PaytmNotificationService;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * What Paytm pushes to us, and the admin's list of it.
 *
 * <p>The receiving address is public (like the Razorpay one: everything under {@code /api/v1/payments/webhook/} is open) and is
 * authenticated by Paytm's checksum. It takes JSON or a form. A good notification is answered 200 whatever we then did with it, so
 * Paytm does not retry because of our own trouble; a wrong checksum is 400.
 */
@RestController
public class PaytmNotificationController {
  private final PaytmNotificationService notifications;

  /** Creates the controller. */
  public PaytmNotificationController(PaytmNotificationService notifications) { this.notifications = notifications; }

  /** Paytm's notification address: set it in the Paytm dashboard as {@code https://<your-domain>/api/v1/payments/webhook/paytm}. */
  @PostMapping("/api/v1/payments/webhook/paytm")
  public ResponseEntity<Map<String, Object>> receive(@RequestBody(required = false) String body, @RequestParam Map<String, String> form) {
    PaytmNotificationService.Result r = notifications.receive(body, form);
    return ResponseEntity.ok(Map.of("status", "ok", "kind", r.kind(), "duplicate", r.duplicate(), "applied", r.applied()));
  }

  /**
   * Admin only: the notifications received, newest first. {@code kind} is PAYMENT_STATUS, REFUND, REFUND_ARN, PAYMENT_ARN, DISPUTE or
   * OTHER; {@code verified=false} lists the ones refused for a wrong checksum.
   */
  @GetMapping("/api/v1/admin/payments/paytm-notifications")
  public Page<PaytmNotificationService.Row> list(@RequestParam(required = false) String kind, @RequestParam(required = false) Boolean verified,
                                                 @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
    return notifications.list(kind, verified, page, size);
  }
}
