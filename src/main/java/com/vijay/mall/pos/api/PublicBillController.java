package com.vijay.mall.pos.api;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.pos.app.BillWhatsAppService;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The link inside a WhatsApp bill message: a plain-text copy of the bill, open to anyone who has the unguessable link (no sign-in). */
@RestController
@RequestMapping("/api/v1/public/bills")
public class PublicBillController {
  private final BillWhatsAppService bills;

  /** Creates the controller. */
  public PublicBillController(BillWhatsAppService bills) { this.bills = bills; }

  /** The bill as text; 404 for an unknown link. Never cached by shared caches. */
  @GetMapping(value = "/{token}", produces = "text/plain;charset=UTF-8")
  public ResponseEntity<String> bill(@PathVariable String token) {
    String text = bills.publicBill(token).orElseThrow(() -> ApiException.notFound("Bill"));
    return ResponseEntity.ok().contentType(new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8))
        .cacheControl(CacheControl.noStore()).body(text);
  }
}
