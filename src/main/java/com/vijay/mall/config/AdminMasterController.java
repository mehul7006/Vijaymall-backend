package com.vijay.mall.config;

import com.vijay.mall.common.security.CurrentUser;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Admin only: opens and closes the lock on the sensitive settings with the shop's {@link MasterPassword}. */
@RestController
@RequestMapping("/api/v1/admin/master")
public class AdminMasterController {
  /** Request header that carries the token of an open lock. */
  public static final String HEADER = "X-Master-Token";

  /**
   * State of the lock.
   * @param configured whether a master password exists at all
   * @param open whether the sensitive settings are open for this call
   */
  @Schema(name = "MasterStatus")
  public record Status(boolean configured, boolean open) {}

  /** Body of the unlock call. */
  @Schema(name = "MasterUnlockBody")
  public record UnlockBody(String password) {}

  /** Body of the change call. */
  @Schema(name = "MasterChangeBody")
  public record ChangeBody(String current, String next) {}

  private final MasterPassword master;

  /** Creates the controller. */
  public AdminMasterController(MasterPassword master) { this.master = master; }

  /** Whether a master password is set, and whether the token sent with this call still works. */
  @GetMapping
  public Status status(@RequestHeader(name = HEADER, required = false) String token) {
    return new Status(master.configured(), master.open(CurrentUser.id(), token));
  }

  /** Opens the sensitive settings for 15 minutes. 403 {@code MASTER_WRONG}, 429 {@code MASTER_LOCKED_OUT} after 5 wrong tries, 409 {@code MASTER_NOT_SET}. */
  @PostMapping("/unlock")
  public MasterPassword.Unlocked unlock(@RequestBody UnlockBody b) { return master.unlock(CurrentUser.id(), b.password()); }

  /** Closes the sensitive settings again. */
  @PostMapping("/lock")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void lock(@RequestHeader(name = HEADER, required = false) String token) { master.lock(token); }

  /** Changes the master password (8 to 64 characters); everyone has to unlock again with the new one. */
  @PostMapping("/password")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void change(@RequestBody ChangeBody b) { master.change(CurrentUser.id(), b.current(), b.next()); }
}
