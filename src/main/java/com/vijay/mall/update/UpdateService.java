package com.vijay.mall.update;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * New versions from GitHub Releases. The server looks for {@code update.json} in the newest release of the configured repository, tells the
 * admin when it names a newer version, and, only when an admin asks for it, downloads the installer, checks it against the signed
 * {@link UpdateManifest} and has Windows run it. The other shop PCs get the same installer from this server.
 */
@Service
public class UpdateService {
  private static final Logger log = LoggerFactory.getLogger(UpdateService.class);
  /** Names in the update folder; {@code run-update.ps1} knows them too. */
  static final String SETUP = "VijaySuperMall-Setup.exe";
  static final String MANIFEST = "update.json";
  static final String RESULT = "result.json";
  private static final int MAX_MANIFEST = 200_000;

  /** Where an update stands: nothing going on, being downloaded, handed to Windows, or stopped by a problem (see {@code error}). */
  public enum State { IDLE, DOWNLOADING, INSTALLING, FAILED }

  /**
   * What the admin's update page shows.
   * @param current the version running now
   * @param latest the newest release found, or null when none was found yet
   * @param available whether {@code latest} is newer than {@code current}
   * @param canInstall whether this server can install by itself (set up by the Windows installer)
   * @param configured whether a repository is set
   * @param percent how much of the installer has arrived, while DOWNLOADING
   * @param lastResult how the last update ended, in plain words, or null
   * @param releasePage the web page of the newest release, to get the phone app or the installer by hand; null while no repository is set
   * @param nightly whether a new version is installed by itself every night at 3 AM
   */
  @Schema(name = "UpdateStatus")
  public record Status(String current, Instant builtAt, String latest, boolean available, String notes, long size, Instant checkedAt, State state, int percent,
                       String error, boolean canInstall, boolean configured, String lastResult, String releasePage, boolean nightly) {}

  private record Found(UpdateManifest manifest, String json) {}

  private final AppVersion version;
  private final RuntimeSettings settings;
  private final UpdateRunner runner;
  private final AuditService audit;
  private final JsonMapper json;
  private final Clock clock;
  private final Path dir;
  private final String host;
  private final PublicKey key;
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();

  private Found found;
  private Instant checkedAt;
  private State state = State.IDLE;
  private int percent;
  private String error;

  /** Creates the service with the public key built into the program. */
  @Autowired
  public UpdateService(AppVersion version, RuntimeSettings settings, UpdateRunner runner, AuditService audit, JsonMapper json, Clock clock,
                       @Value("${app.update.dir:}") String dir, @Value("${app.update.host:https://github.com}") String host) throws IOException {
    this(version, settings, runner, audit, json, clock, dir, host,
        UpdateManifest.publicKey(new ClassPathResource("update-public-key.pem").getContentAsString(StandardCharsets.US_ASCII)));
  }

  UpdateService(AppVersion version, RuntimeSettings settings, UpdateRunner runner, AuditService audit, JsonMapper json, Clock clock, String dir, String host,
                PublicKey key) {
    this.version = version;
    this.settings = settings;
    this.runner = runner;
    this.audit = audit;
    this.json = json;
    this.clock = clock;
    this.dir = dir == null || dir.isBlank() ? null : Path.of(dir.trim());
    this.host = host.replaceAll("/+$", "");
    this.key = key;
  }

  private String repository() { return settings.get(Settings.UPDATE_REPOSITORY).trim(); }

  private boolean canInstall() { return dir != null && runner.available(); }

  /** Where things stand now; asks nobody. */
  public synchronized Status status() {
    UpdateManifest m = found == null ? null : found.manifest();
    String last = lastResult();
    if (state == State.INSTALLING && last != null) { // the script has ended and this server is still the old one
      state = State.FAILED;
      error = last;
    }
    return new Status(version.version(), version.builtAt(), m == null ? null : m.version(), newer(m), m == null ? "" : m.notes(), m == null ? 0 : m.size(), checkedAt,
        state, percent, error, canInstall(), !repository().isEmpty(), last,
        repository().isEmpty() ? null : host + "/" + repository() + "/releases/latest", settings.getBool(Settings.UPDATE_NIGHTLY));
  }

  private boolean newer(UpdateManifest m) { return m != null && AppVersion.compare(m.version(), version.version()) > 0; }

  /** Looks every 6 hours, first two minutes after the start, when a repository is set and the admin left the check on. */
  @Scheduled(initialDelay = 120_000, fixedDelay = 6 * 3_600_000)
  public void autoCheck() {
    if (repository().isEmpty() || !settings.getBool(Settings.UPDATE_AUTO_CHECK)) return;
    check();
  }

  /**
   * Every night at 03:00 shop time, when the admin switched it on: looks for a new version and installs it without asking. Nothing happens
   * when there is none, when this server cannot install, or when an update is already running.
   */
  @Scheduled(cron = "0 0 3 * * *", zone = "Asia/Kolkata")
  public void nightlyInstall() {
    if (repository().isEmpty() || !settings.getBool(Settings.UPDATE_NIGHTLY) || !canInstall()) return;
    Status s = check();
    if (!s.available() || s.state() == State.DOWNLOADING || s.state() == State.INSTALLING) return;
    try {
      log.info("Nightly update: installing {}", s.latest());
      install(null);
    } catch (ApiException e) {
      log.info("Nightly update skipped: {}", e.getMessage());
    }
  }

  /** Switches the nightly install on or off. */
  public Status setNightly(boolean on, UUID actor) {
    settings.save(List.of(new RuntimeSettings.Change(Settings.UPDATE_NIGHTLY.key(), Boolean.toString(on))), actor);
    return status();
  }

  /** Asks GitHub for the newest release now. A problem ends up in {@code error}; it never throws. */
  public Status check() {
    String repo = repository();
    Found f = null;
    String problem = null;
    if (repo.isEmpty()) {
      problem = "No update repository is set.";
    } else {
      try {
        f = fetch(repo);
      } catch (UpdateManifest.Invalid e) {
        problem = e.getMessage();
      } catch (IOException e) {
        problem = "The update server could not be reached. Check the internet connection.";
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        problem = "The check was interrupted.";
      }
    }
    synchronized (this) {
      if (state == State.DOWNLOADING || state == State.INSTALLING) return status();
      checkedAt = clock.instant();
      error = problem;
      state = State.IDLE;
      if (f != null) found = f;
      if (problem != null) log.warn("Update check: {}", problem);
      else log.info("Update check: newest release is {}, this server is {}", f.manifest().version(), version.version());
      return status();
    }
  }

  private Found fetch(String repo) throws IOException, InterruptedException, UpdateManifest.Invalid {
    HttpResponse<InputStream> r = client.send(request(host + "/" + repo + "/releases/latest/download/" + MANIFEST, Duration.ofSeconds(30)),
        HttpResponse.BodyHandlers.ofInputStream());
    try (InputStream in = r.body()) {
      if (r.statusCode() == 404) throw new UpdateManifest.Invalid("No release with an update.json was found in " + repo + " (is the repository public?).");
      if (r.statusCode() != 200) throw new UpdateManifest.Invalid("The update server answered with an error (" + r.statusCode() + ").");
      String text = new String(in.readNBytes(MAX_MANIFEST), StandardCharsets.UTF_8);
      return new Found(UpdateManifest.read(text, key, json), text);
    }
  }

  private static HttpRequest request(String url, Duration timeout) {
    return HttpRequest.newBuilder(URI.create(url)).timeout(timeout).header("User-Agent", "shop-updater").GET().build();
  }

  /**
   * Downloads and installs the newest release. Answers at once; the page follows {@link #status()}. The shop's server stops for a few minutes
   * while the installer runs (it backs the database up first).
   * @throws ApiException 409 {@code UPDATE_NOT_SUPPORTED}, {@code UPDATE_RUNNING} or {@code UPDATE_NONE}
   */
  public Status install(UUID actor) {
    Found f;
    String repo = repository();
    synchronized (this) {
      if (!canInstall()) throw ApiException.conflict("UPDATE_NOT_SUPPORTED", "This server was not set up by the Windows installer, so it cannot update itself", Map.of());
      if (state == State.DOWNLOADING || state == State.INSTALLING) throw ApiException.conflict("UPDATE_RUNNING", "An update is already being installed", Map.of());
      if (found == null || !newer(found.manifest()) || repo.isEmpty()) throw ApiException.conflict("UPDATE_NONE", "There is no newer version to install", Map.of());
      f = found;
      state = State.DOWNLOADING;
      percent = 0;
      error = null;
    }
    audit.log(actor, "APP_UPDATE", "app_version", null, version.version() + " -> " + f.manifest().version() + (actor == null ? " (nightly)" : ""));
    Thread.ofVirtual().name("app-update").start(() -> run(repo, f));
    return status();
  }

  void run(String repo, Found f) {
    try {
      download(repo, f);
      Files.deleteIfExists(dir.resolve(RESULT)); // before INSTALLING: status() takes a result found then as the end of this update
      synchronized (this) { state = State.INSTALLING; }
      runner.start();
      log.info("Update to {} handed to Windows", f.manifest().version());
    } catch (UpdateManifest.Invalid e) {
      fail(e.getMessage());
    } catch (IOException e) {
      log.warn("Update failed", e);
      fail("The update could not be downloaded or started. Check the internet connection and the free disk space, then try again.");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fail("The update was interrupted.");
    } catch (RuntimeException e) {
      log.error("Update failed", e);
      fail("The update could not be started.");
    }
  }

  private synchronized void fail(String why) {
    state = State.FAILED;
    error = why;
    log.warn("Update stopped: {}", why);
  }

  private void download(String repo, Found f) throws IOException, InterruptedException, UpdateManifest.Invalid {
    UpdateManifest m = f.manifest();
    Files.createDirectories(dir);
    Path part = dir.resolve(SETUP + ".part");
    String url = host + "/" + repo + "/releases/download/v" + m.version() + "/" + m.file();
    HttpResponse<InputStream> r = client.send(request(url, Duration.ofMinutes(60)), HttpResponse.BodyHandlers.ofInputStream());
    MessageDigest sha = sha256();
    try (InputStream in = new DigestInputStream(r.body(), sha)) {
      if (r.statusCode() != 200) throw new UpdateManifest.Invalid("The installer " + m.file() + " was not found in the release (" + r.statusCode() + ").");
      try (OutputStream out = Files.newOutputStream(part)) {
        byte[] buf = new byte[1 << 16];
        long done = 0;
        for (int n; (n = in.read(buf)) > 0; ) {
          done += n;
          if (done > m.size()) break; // longer than signed: the check below refuses it
          out.write(buf, 0, n);
          synchronized (this) { percent = (int) (done * 100 / m.size()); }
        }
      }
    }
    if (Files.size(part) != m.size() || !HexFormat.of().formatHex(sha.digest()).equals(m.sha256())) {
      Files.deleteIfExists(part);
      throw new UpdateManifest.Invalid("The downloaded installer is damaged or was changed, so it was not run. Try again.");
    }
    Files.writeString(dir.resolve(MANIFEST), f.json());
    Files.move(part, dir.resolve(SETUP), StandardCopyOption.REPLACE_EXISTING);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** How the last update ended, as {@code run-update.ps1} wrote it; null when there was none. */
  private String lastResult() {
    if (dir == null) return null;
    try {
      JsonNode n = json.readTree(Files.readString(dir.resolve(RESULT)));
      return n.path("message").asString("");
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  // ---------- for the other shop PCs ----------
  /**
   * The signed {@code update.json} of the installer kept here, when it is the version this server runs (so the other PCs never get ahead of the
   * server). They check the signature themselves.
   */
  public Optional<String> offered() {
    if (dir == null || !Files.isRegularFile(dir.resolve(SETUP))) return Optional.empty();
    try {
      String text = Files.readString(dir.resolve(MANIFEST));
      return UpdateManifest.read(text, key, json).version().equals(version.version()) ? Optional.of(text) : Optional.empty();
    } catch (IOException | UpdateManifest.Invalid e) {
      return Optional.empty();
    }
  }

  /** The installer itself, when {@link #offered()} has something. */
  public Optional<Path> setupFile() { return offered().map(_ -> dir.resolve(SETUP)); }
}
