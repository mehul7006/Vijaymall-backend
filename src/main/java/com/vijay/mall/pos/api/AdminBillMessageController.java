package com.vijay.mall.pos.api;

import com.vijay.mall.common.Page;
import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.pos.app.BillWhatsAppService;
import com.vijay.mall.pos.infra.BillMessageRepository.Listed;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin only (under /admin): the WhatsApp messages of counter bills, to find the ones that failed and send them again. */
@RestController
@RequestMapping("/api/v1/admin/bill-messages")
public class AdminBillMessageController {
  /** Request body of a resend: the bills (sale ids) to send again. */
  @Schema(name = "BillMessageResendBody")
  public record ResendBody(List<UUID> saleIds) {}

  /** How many bills were queued again. */
  @Schema(name = "BillMessageResendResult")
  public record ResendResult(int queued) {}

  private final BillWhatsAppService whatsapp;

  /** Creates the controller. */
  public AdminBillMessageController(BillWhatsAppService whatsapp) { this.whatsapp = whatsapp; }

  /** Messages newest first. {@code status} PROBLEM (default: failed, or retrying after an error), FAILED, PENDING, SENT or ALL. */
  @GetMapping
  public Page<Listed> list(@RequestParam(required = false) String status, @RequestParam(defaultValue = "0") int page,
                           @RequestParam(defaultValue = "50") int size) {
    return whatsapp.list(status, page, size);
  }

  /** Sends these bills again to the number on each message; bills already sent are skipped. 409 {@code WHATSAPP_OFF} when switched off. */
  @PostMapping("/resend")
  public ResendResult resend(@RequestBody ResendBody b) { return new ResendResult(whatsapp.resend(CurrentUser.id(), b == null ? null : b.saleIds())); }
}
