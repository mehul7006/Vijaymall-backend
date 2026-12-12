package com.vijay.mall.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.vijay.mall.common.audit.AuditService;
import com.vijay.mall.common.error.ApiException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MasterPasswordTest {
  private static final String PW = "Shop#2026 lock";
  private final UUID admin = UUID.randomUUID();
  private final AppSettingJpa jpa = mock(AppSettingJpa.class);
  private SettingEntity row;
  private Instant now = Instant.parse("2026-12-12T10:00:00Z");
  private final Clock clock = new Clock() {
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId z) { return this; }
    @Override public Instant instant() { return now; }
  };

  private MasterPassword with(String installerHash) {
    return new MasterPassword(jpa, mock(AuditService.class), clock, installerHash);
  }

  @BeforeEach
  void table() {
    when(jpa.findById(MasterPassword.ROW)).thenAnswer(_ -> Optional.ofNullable(row));
    when(jpa.save(any())).thenAnswer(i -> row = i.getArgument(0));
  }

  private static void refused(ThrowingCallable c, String code) {
    assertThatThrownBy(c).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
  }

  @Test
  void withoutAPasswordNothingIsLocked() {
    MasterPassword m = with("");
    assertThat(m.configured()).isFalse();
    assertThat(m.open(admin, null)).isTrue();
    refused(() -> m.unlock(admin, PW), "MASTER_NOT_SET");
  }

  @Test
  void theRightPasswordOpensForThatAdminAndForFifteenMinutes() {
    MasterPassword m = with(MasterPassword.hash(PW, 1000));
    assertThat(m.open(admin, null)).isFalse();
    assertThat(m.open(admin, "made-up")).isFalse();
    String token = m.unlock(admin, PW).token();
    assertThat(m.open(admin, token)).isTrue();
    assertThat(m.open(UUID.randomUUID(), token)).isFalse();
    now = now.plus(Duration.ofMinutes(15));
    assertThat(m.open(admin, token)).isFalse();
    String again = m.unlock(admin, PW).token();
    m.lock(again);
    m.lock(null);
    assertThat(m.open(admin, again)).isFalse();
  }

  @Test
  void fiveWrongTriesCloseItEvenForTheRightPassword() {
    MasterPassword m = with(MasterPassword.hash(PW, 1000));
    for (int i = 0; i < 5; i++) refused(() -> m.unlock(admin, "wrong password"), "MASTER_WRONG");
    refused(() -> m.unlock(UUID.randomUUID(), PW), "MASTER_LOCKED_OUT");
    now = now.plus(Duration.ofMinutes(15));
    assertThat(m.unlock(admin, PW).token()).isNotBlank();
  }

  @Test
  void aChangedPasswordWinsUntilTheInstallerSetsANewOne() {
    String installed = MasterPassword.hash(PW, 1000);
    MasterPassword m = with(installed);
    String open = m.unlock(admin, PW).token();
    assertThatThrownBy(() -> m.change(admin, PW, "short")).isInstanceOf(ApiException.class);
    refused(() -> m.change(admin, "not this one", "Another-pass-1"), "MASTER_WRONG");
    m.change(admin, PW, "Another-pass-1");
    assertThat(m.open(admin, open)).isFalse();
    refused(() -> m.unlock(admin, PW), "MASTER_WRONG");
    assertThat(with(installed).unlock(admin, "Another-pass-1").token()).isNotBlank(); // after a restart
    assertThat(row.value).doesNotContain("Another-pass-1");

    MasterPassword reinstalled = with(MasterPassword.hash("Typed in setup", 1000));
    assertThat(reinstalled.unlock(admin, "Typed in setup").token()).isNotBlank();
    refused(() -> reinstalled.unlock(admin, "Another-pass-1"), "MASTER_WRONG");
  }

  @Test
  void aDamagedHashMatchesNothing() {
    for (String bad : new String[] {"x", "pbkdf2:a:b:c", "pbkdf2:1000:AAAA:AAAA", "pbkdf2:999999999:AAAA:" + "A".repeat(44), "md5:1:AAAA:AAAA"}) {
      assertThat(MasterPassword.matches(PW, bad)).as(bad).isFalse();
    }
  }

  @Test
  void connectionDetailsAreSensitiveButTheEverydaySwitchesAreNot() {
    for (var d : Settings.ALL) if (d.secret()) assertThat(d.sensitive()).as(d.key()).isTrue();
    assertThat(Settings.UPDATE_REPOSITORY.sensitive()).isTrue();
    assertThat(Settings.WHATSAPP_API_BASE_URL.sensitive()).isTrue();
    assertThat(Settings.WHATSAPP_ENABLED.sensitive()).isFalse();
    assertThat(Settings.WHATSAPP_NOTIFY_PACKED.sensitive()).isFalse();
    assertThat(Settings.BANK_REQUIRE_ACCOUNT.sensitive()).isFalse();
  }
}
