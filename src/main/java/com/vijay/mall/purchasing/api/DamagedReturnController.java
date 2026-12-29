package com.vijay.mall.purchasing.api;

import com.vijay.mall.common.security.CurrentUser;
import com.vijay.mall.purchasing.app.DamagedReturnService;
import com.vijay.mall.purchasing.app.PurchaseReturnService.ReturnView;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Sends stock already removed as damaged or expired back to its supplier. */
@RestController
public class DamagedReturnController {
  /** How many of the removed units go back. */
  @Schema(name = "RemovalSupplierReturnBody")
  public record Body(@NotNull Integer qty) {}

  private final DamagedReturnService service;

  /** Creates the controller. */
  public DamagedReturnController(DamagedReturnService service) { this.service = service; }

  /** Makes a debit note on the purchase bill of the removed goods and takes their cost off the loss. Needs an Idempotency-Key. */
  @PostMapping("/api/v1/admin/stock/removals/{id}/supplier-return")
  @ResponseStatus(HttpStatus.CREATED)
  public ReturnView send(@RequestHeader(value = "Idempotency-Key", required = false) String key, @PathVariable UUID id, @Valid @RequestBody Body b) {
    return service.sendRemoval(CurrentUser.id(), key, id, b.qty());
  }
}
