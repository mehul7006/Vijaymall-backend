package com.vijay.mall.notification.api;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.notification.app.OrderWhatsAppService;
import com.vijay.mall.notification.infra.OrderMessageRepository.Message;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin only: the WhatsApp messages about online orders, to see what went out and send failed ones again. */
@RestController
@RequestMapping("/api/v1/admin/order-messages")
public class AdminOrderMessageController {
  /** The messages to send again. */
  @Schema(name = "OrderMessageResendBody")
  public record ResendBody(List<UUID> ids) {}

  /** How many were queued. */
  @Schema(name = "OrderMessageResendResult")
  public record ResendResult(int queued) {}

  private final OrderWhatsAppService whatsapp;

  /** Creates the controller. */
  public AdminOrderMessageController(OrderWhatsAppService whatsapp) { this.whatsapp = whatsapp; }

  /** Messages newest first. {@code status} PROBLEM (default: failed, or retrying after an error), FAILED, PENDING, SENT or ALL. */
  @GetMapping
  public Page<Message> list(@RequestParam(required = false) String status, @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
    return whatsapp.list(status, page, size);
  }

  /** Sends these messages again; already sent ones are skipped. 409 {@code WHATSAPP_OFF} while WhatsApp is switched off. */
  @PostMapping("/resend")
  public ResendResult resend(@RequestBody ResendBody b) { return new ResendResult(whatsapp.resend(CurrentUser.id(), b.ids())); }
}
