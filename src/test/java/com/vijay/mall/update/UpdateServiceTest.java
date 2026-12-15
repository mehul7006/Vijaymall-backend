package com.vijay.mall.update;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.config.RuntimeSettings;
import com.vijay.mall.config.Settings;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** Updates against a small local web server that stands in for GitHub. */
class UpdateServiceTest {
  private static final byte[] SETUP = "pretend installer".getBytes(StandardCharsets.UTF_8);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static KeyPair keys;
  private static KeyPair strangers;

  @TempDir Path dir;
  private final Map<String, byte[]> files = new ConcurrentHashMap<>();
  private final RuntimeSettings settings = mock(RuntimeSettings.class);
  private final UpdateRunner runner = mock(UpdateRunner.class);
  private final AppVersion version = mock(AppVersion.class);
  private HttpServer web;

  @BeforeAll
  static void keys() throws Exception {
    KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
    g.initialize(2048);
    keys = g.generateKeyPair();
    strangers = g.generateKeyPair();
  }

  @BeforeEach
  void start() throws Exception {
    web = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    web.createContext("/", x -> {
      byte[] b = files.get(x.getRequestURI().getPath());
      x.sendResponseHeaders(b == null ? 404 : 200, b == null ? -1 : b.length);
      if (b != null) x.getResponseBody().write(b);
      x.close();
    });
    web.start();
    when(settings.get(Settings.UPDATE_REPOSITORY)).thenReturn("shop/releases");
    when(settings.getBool(Settings.UPDATE_AUTO_CHECK)).thenReturn(true);
    when(version.version()).thenReturn("1.1.0");
    when(runner.available()).thenReturn(true);
  }

  @AfterEach
  void stop() { web.stop(0); }

  private UpdateService service() {
    return new UpdateService(version, settings, runner, mock(AuditService.class), JSON, Clock.systemUTC(), dir.toString(),
        "http://127.0.0.1:" + web.getAddress().getPort(), keys.getPublic());
  }

  private static String manifest(String v, byte[] content, KeyPair k) throws Exception {
    byte[] p = JSON.writeValueAsBytes(Map.of("version", v, "file", "Setup-" + v + ".exe", "size", content.length, "sha256",
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)), "notes", "નવું: \"WhatsApp\""));
    Signature s = Signature.getInstance("SHA256withRSA");
    s.initSign(k.getPrivate());
    s.update(p);
    return JSON.writeValueAsString(Map.of("payload", Base64.getEncoder().encodeToString(p), "signature", Base64.getEncoder().encodeToString(s.sign())));
  }

  private void release(String v, String manifest, byte[] content) {
    files.put("/shop/releases/releases/latest/download/update.json", manifest.getBytes(StandardCharsets.UTF_8));
    files.put("/shop/releases/releases/download/v" + v + "/Setup-" + v + ".exe", content);
  }

  /** Waits until the update is no longer downloading, and a failure to start it has been noticed. */
  private static UpdateService.Status until(UpdateService s, UpdateService.State want) throws InterruptedException {
    for (int i = 0; i < 100 && s.status().state() != want; i++) Thread.sleep(50);
    return s.status();
  }

  @Test
  void aNewerSignedReleaseIsOfferedDownloadedAndStarted() throws Exception {
    release("1.2.0", manifest("1.2.0", SETUP, keys), SETUP);
    UpdateService s = service();
    s.autoCheck();
    assertThat(s.status().available()).isTrue();
    assertThat(s.status().latest()).isEqualTo("1.2.0");
    assertThat(s.status().notes()).isEqualTo("નવું: \"WhatsApp\"");
    s.install(UUID.randomUUID());
    verify(runner, timeout(5000)).start();
    assertThat(until(s, UpdateService.State.INSTALLING).state()).isEqualTo(UpdateService.State.INSTALLING);
    assertThat(Files.readAllBytes(dir.resolve(UpdateService.SETUP))).isEqualTo(SETUP);
    assertThatThrownBy(() -> s.install(UUID.randomUUID())).isInstanceOf(ApiException.class);

    // the other PCs get it only from a server that already runs it
    assertThat(s.offered()).isEmpty();
    when(version.version()).thenReturn("1.2.0");
    assertThat(service().offered()).isPresent();
    assertThat(service().setupFile()).contains(dir.resolve(UpdateService.SETUP));

    // the script ended while the old server still runs: the admin is told why
    Files.writeString(dir.resolve(UpdateService.RESULT), "{\"message\":\"Setup stopped\"}");
    assertThat(s.status().state()).isEqualTo(UpdateService.State.FAILED);
    assertThat(s.status().error()).isEqualTo("Setup stopped");
  }

  @Test
  void aReleaseSignedBySomeoneElseOrChangedIsRefused() throws Exception {
    release("1.2.0", manifest("1.2.0", SETUP, strangers), SETUP);
    UpdateService s = service();
    assertThat(s.check().error()).contains("not signed");
    assertThat(s.status().available()).isFalse();
    release("1.2.0", "<html>not json</html>", SETUP);
    assertThat(s.check().error()).contains("could not be read");

    release("1.2.0", manifest("1.2.0", SETUP, keys), "another program!!".getBytes(StandardCharsets.UTF_8)); // same length, other content
    assertThat(s.check().error()).isNull();
    s.install(UUID.randomUUID());
    assertThat(until(s, UpdateService.State.FAILED).error()).contains("damaged or was changed");
    verify(runner, never()).start();
    assertThat(dir.resolve(UpdateService.SETUP)).doesNotExist();
  }

  @Test
  void anOlderOrSameReleaseIsNotAnUpdate() throws Exception {
    for (String v : new String[] {"1.1.0", "1.0.9"}) {
      release(v, manifest(v, SETUP, keys), SETUP);
      UpdateService s = service();
      assertThat(s.check().available()).as(v).isFalse();
      assertThatThrownBy(() -> s.install(UUID.randomUUID())).isInstanceOf(ApiException.class);
    }
  }

  @Test
  void problemsAreSaidInPlainWords() throws Exception {
    UpdateService s = service();
    assertThat(s.check().error()).contains("No release");
    when(settings.get(Settings.UPDATE_REPOSITORY)).thenReturn("");
    assertThat(s.check().error()).contains("No update repository");
    when(settings.get(Settings.UPDATE_REPOSITORY)).thenReturn("shop/releases");
    release("1.2.0", manifest("1.2.0", SETUP, keys), SETUP);
    s.check();
    doThrow(new IOException("no task")).when(runner).start();
    s.install(UUID.randomUUID());
    assertThat(until(s, UpdateService.State.FAILED).error()).contains("could not be downloaded or started");
    when(runner.available()).thenReturn(false);
    assertThatThrownBy(() -> s.install(UUID.randomUUID())).isInstanceOf(ApiException.class);
    web.stop(0);
    assertThat(s.check().error()).contains("could not be reached");
  }

  @Test
  void versionsAreComparedByNumber() {
    assertThat(AppVersion.compare("1.10.0", "1.9.9")).isPositive();
    assertThat(AppVersion.compare("1.2", "1.2.0")).isZero();
    assertThat(AppVersion.compare("0.0.0-dev", "1.0.0")).isNegative();
  }

  @Test
  void theNightlyJobInstallsANewerReleaseOnlyWhenSwitchedOn() throws Exception {
    release("1.2.0", manifest("1.2.0", SETUP, keys), SETUP);
    UpdateService s = service();
    when(settings.getBool(Settings.UPDATE_NIGHTLY)).thenReturn(false);
    s.nightlyInstall();
    assertThat(s.status().latest()).isNull(); // switched off: not even a check
    verify(runner, never()).start();

    when(settings.getBool(Settings.UPDATE_NIGHTLY)).thenReturn(true);
    assertThat(s.status().nightly()).isTrue();
    s.nightlyInstall();
    verify(runner, timeout(5000)).start();
    assertThat(until(s, UpdateService.State.INSTALLING).state()).isEqualTo(UpdateService.State.INSTALLING);
  }

  @Test
  void theNightlyJobDoesNothingWithoutANewerRelease() throws Exception {
    release("1.1.0", manifest("1.1.0", SETUP, keys), SETUP);
    when(settings.getBool(Settings.UPDATE_NIGHTLY)).thenReturn(true);
    UpdateService s = service();
    s.nightlyInstall();
    assertThat(s.status().latest()).isEqualTo("1.1.0");
    assertThat(s.status().state()).isEqualTo(UpdateService.State.IDLE);
    verify(runner, never()).start();
  }
}
