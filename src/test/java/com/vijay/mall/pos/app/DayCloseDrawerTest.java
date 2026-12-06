package com.vijay.mall.pos.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.vijay.mall.pos.infra.DayCloseRepository;
import com.vijay.mall.pos.infra.DayCloseRepository.ShiftRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The day's drawer across shifts: money taken out between shifts is not a shortage, and a shift from the night before starts the day right. */
class DayCloseDrawerTest {
  private static final Instant FROM = Instant.parse("2026-11-21T18:30:00Z"); // 22 Nov 00:00 India
  private static final Instant TO = FROM.plusSeconds(86_400);
  private final ShiftService shifts = mock(ShiftService.class);
  private final DayCloseService service = new DayCloseService(mock(DayCloseRepository.class), mock(PosReportService.class), shifts, Clock.systemUTC());

  private static ShiftRow shift(Instant opened, long opening, Instant closed, Long counted) {
    return new ShiftRow(UUID.randomUUID(), UUID.randomUUID(), "x", opened, opening, "CUSTOM", 0, null, "", closed, null, counted, null, "");
  }

  @Test
  void ownerTakingCashOutBetweenShiftsIsNotAShortage() {
    // A opens with 1,000 and sells 4,000 cash: counts 5,000. The owner takes 3,000. B opens with 2,000, sells 500 cash, counts 2,500.
    var a = shift(FROM.plusSeconds(3600), 100_000, FROM.plusSeconds(7200), 500_000L);
    var b = shift(FROM.plusSeconds(7300), 200_000, FROM.plusSeconds(9000), 250_000L);
    var d = service.drawer(List.of(a, b), FROM, TO, 450_000, 0);
    assertThat(d.openingPaise()).isEqualTo(100_000);
    assertThat(d.betweenShiftsPaise()).isEqualTo(-300_000);
    assertThat(d.expectedClosingPaise()).isEqualTo(250_000);
    assertThat(d.countedPaise()).isEqualTo(250_000);
    assertThat(d.variancePaise()).isZero();
    assertThat(d.nextOpeningSuggestionPaise()).isEqualTo(250_000);
  }

  @Test
  void twoDrawersAtOnceAreAddedUp() {
    var a = shift(FROM.plusSeconds(3600), 100_000, FROM.plusSeconds(20_000), 150_000L);
    var b = shift(FROM.plusSeconds(4000), 50_000, FROM.plusSeconds(21_000), 70_000L);
    var d = service.drawer(List.of(a, b), FROM, TO, 70_000, 0);
    assertThat(d.betweenShiftsPaise()).isEqualTo(50_000);
    assertThat(d.expectedClosingPaise()).isEqualTo(220_000);
    assertThat(d.countedPaise()).isEqualTo(220_000);
    assertThat(d.variancePaise()).isZero();
  }

  @Test
  void aShiftFromTheNightBeforeStartsTheDayWithWhatItsDrawerHeldAtMidnight() {
    var night = shift(FROM.minusSeconds(7200), 100_000, FROM.plusSeconds(3600), 160_000L);
    when(shifts.expectedCash(eq(night.id()), any(), any(), anyLong(), eq(FROM))).thenReturn(140_000L);
    var d = service.drawer(List.of(night), FROM, TO, 20_000, 0);
    assertThat(d.openingPaise()).isEqualTo(140_000);
    assertThat(d.expectedClosingPaise()).isEqualTo(160_000);
    assertThat(d.variancePaise()).isZero();
  }

  @Test
  void whileAShiftIsOpenNothingIsCountedYetAndNoShiftMeansNoOpening() {
    var open = shift(FROM.plusSeconds(3600), 100_000, null, null);
    var d = service.drawer(List.of(open), FROM, TO, 5_000, 1_000);
    assertThat(d.countedPaise()).isNull();
    assertThat(d.variancePaise()).isNull();
    assertThat(d.nextOpeningSuggestionPaise()).isEqualTo(104_000);
    var none = service.drawer(List.of(), FROM, TO, 5_000, 1_000);
    assertThat(none.openingPaise()).isZero();
    assertThat(none.expectedClosingPaise()).isEqualTo(4_000);
  }
}
