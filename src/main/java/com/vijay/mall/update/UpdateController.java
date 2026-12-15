package com.vijay.mall.update;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.security.CurrentUser;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Which version runs here, and the update page of the admin. */
@RestController
public class UpdateController {
  /** The version of this server; the web app, the Windows program and the phone app compare their own with it. */
  @Schema(name = "AppVersionView")
  public record VersionView(String version, Instant builtAt) {}

  private final AppVersion version;
  private final UpdateService updates;

  /** Creates the controller. */
  public UpdateController(AppVersion version, UpdateService updates) {
    this.version = version;
    this.updates = updates;
  }

  /** Public: the version of this server. */
  @GetMapping("/api/v1/public/version")
  public ResponseEntity<VersionView> version() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new VersionView(version.version(), version.builtAt()));
  }

  /** Admin: where updates stand. */
  @GetMapping("/api/v1/admin/updates")
  public UpdateService.Status status() { return updates.status(); }

  /** Admin: looks for a new version now; a problem is reported in {@code error}. */
  @PostMapping("/api/v1/admin/updates/check")
  public UpdateService.Status check() { return updates.check(); }

  /** Admin: downloads and installs the newest version. 409 when there is none, one is already running, or this server cannot install. */
  @PostMapping("/api/v1/admin/updates/install")
  public UpdateService.Status install() { return updates.install(CurrentUser.id()); }

  /** What the admin sends to switch the nightly install on or off. */
  @Schema(name = "UpdateNightlyRequest")
  public record NightlyRequest(boolean enabled) {}

  /** Admin: installs new versions by itself every night at 3 AM, or stops doing so. */
  @PutMapping("/api/v1/admin/updates/nightly")
  public UpdateService.Status nightly(@RequestBody NightlyRequest body) { return updates.setNightly(body.enabled(), CurrentUser.id()); }

  /** Public: the signed description of the installer kept for the other shop PCs; 404 when there is none. It holds nothing secret. */
  @GetMapping(value = "/api/v1/public/update", produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<String> offered() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(updates.offered().orElseThrow(() -> ApiException.notFound("Update")));
  }

  /** Public: that installer. */
  @GetMapping("/api/v1/public/update/setup")
  public ResponseEntity<Resource> setup() {
    Resource file = new FileSystemResource(updates.setupFile().orElseThrow(() -> ApiException.notFound("Update")));
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(UpdateService.SETUP).build().toString()).body(file);
  }
}
