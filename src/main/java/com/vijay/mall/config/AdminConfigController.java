package com.vijay.mall.config;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.security.CurrentUser;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The admin's configuration screen: payment keys, push, SMS, e-mail, log levels, delivery, counter rules. Admin only (everything
 * under /admin). Secrets are never sent back: the screen only learns whether each is set. History of changes is in the audit log
 * (entity app_setting).
 */
@RestController
@RequestMapping("/api/v1/admin/config")
public class AdminConfigController {
  /**
   * One section of the config screen.
   * @param group the group name, for example {@code PAYMENT}
   * @param label the heading shown to the admin
   * @param items the settings in the group
   */
  public record Group(String group, String label, List<RuntimeSettings.Row> items) {}

  /**
   * What the config screen loads.
   * @param groups all settings, grouped
   * @param issues plain-language warnings about half-finished set-ups
   * @param locked true while the sensitive settings are left out because the master password was not typed
   */
  @Schema(name = "ConfigView")
  public record View(List<Group> groups, List<String> issues, boolean locked) {}

  /**
   * Body of the save call.
   * @param changes at least one change; a blank value clears the setting
   */
  public record SaveBody(@NotEmpty List<RuntimeSettings.Change> changes) {}

  /**
   * Optional body of a connection test.
   * @param args extras for the test, for example the mobile number or e-mail to send a test message to
   */
  public record TestBody(Map<String, String> args) {}

  private static final Logger log = LoggerFactory.getLogger(AdminConfigController.class);

  private final RuntimeSettings settings;
  private final BootstrapStatus bootstrap;
  private final List<ConnectionTester> testers;
  private final MasterPassword master;

  /** Creates the controller. */
  public AdminConfigController(RuntimeSettings settings, BootstrapStatus bootstrap, List<ConnectionTester> testers, MasterPassword master) {
    this.master = master;
    this.settings = settings;
    this.bootstrap = bootstrap;
    this.testers = testers;
  }

  private View view(boolean open) {
    Map<String, Group> groups = new LinkedHashMap<>();
    for (RuntimeSettings.Row r : settings.view()) {
      if (!open && Settings.find(r.key()).sensitive()) continue;
      groups.computeIfAbsent(r.group(), g -> new Group(g, r.groupLabel(), new ArrayList<>())).items().add(r);
    }
    return new View(List.copyOf(groups.values()), settings.issues(), !open);
  }

  /**
   * All runtime settings with where each value comes from; secrets are reported only as set or not set. While a master password is set and
   * the call carries no valid {@code X-Master-Token}, the sensitive settings are left out and {@code locked} is true.
   */
  @GetMapping
  public View get(@RequestHeader(name = AdminMasterController.HEADER, required = false) String masterToken) {
    return view(master.open(CurrentUser.id(), masterToken));
  }

  /**
   * Saves the listed settings together or not at all. A blank value clears a setting (back to the server's own value or default); a
   * secret you do not list stays as it is. Takes effect straight away, no restart. 403 {@code MASTER_LOCKED} when a sensitive setting is
   * listed while the lock is closed (nothing is saved then).
   */
  @PutMapping
  public View save(@Valid @RequestBody SaveBody body, @RequestHeader(name = AdminMasterController.HEADER, required = false) String masterToken) {
    boolean open = master.open(CurrentUser.id(), masterToken);
    if (!open) {
      for (RuntimeSettings.Change c : body.changes()) {
        Settings.Def d = c == null || c.key() == null ? null : Settings.find(c.key());
        if (d != null && d.sensitive()) {
          throw new ApiException(HttpStatus.FORBIDDEN, "MASTER_LOCKED", "This setting is protected by the master password", Map.of("key", d.key()));
        }
      }
    }
    settings.save(body.changes(), CurrentUser.id());
    return view(open);
  }

  /** The settings the server needs before it can open the database; read-only, values never shown. */
  @GetMapping("/bootstrap")
  public List<BootstrapStatus.Item> bootstrap() { return bootstrap.items(); }

  /**
   * Tries the saved credentials for real: target is razorpay, fcm, sms or email. Uses the hidden keys, so it needs the master password:
   * 403 {@code MASTER_LOCKED} while the lock is closed.
   */
  @PostMapping("/test/{target}")
  public ConnectionTester.Result test(@PathVariable String target, @RequestBody(required = false) TestBody body,
                                      @RequestHeader(name = AdminMasterController.HEADER, required = false) String masterToken) {
    if (!master.open(CurrentUser.id(), masterToken)) {
      throw new ApiException(HttpStatus.FORBIDDEN, "MASTER_LOCKED", "Testing a connection needs the master password", Map.of("target", target));
    }
    ConnectionTester t = testers.stream().filter(x -> x.target().equals(target)).findFirst().orElseThrow(() -> ApiException.notFound("Test"));
    ConnectionTester.Result result = t.test(body == null || body.args() == null ? Map.of() : body.args());
    log.atInfo().setMessage("Config test {} {}").addArgument(target).addArgument(result.ok() ? "passed" : "failed").addKeyValue("event", "config-test")
        .addKeyValue("target", target).addKeyValue("ok", result.ok()).addKeyValue("actor", String.valueOf(CurrentUser.id())).log();
    return result;
  }
}
