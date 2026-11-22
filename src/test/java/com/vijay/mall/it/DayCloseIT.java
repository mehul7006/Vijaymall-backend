package com.vijay.mall.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.support.IntegrationTestBase;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Starting a day from the last closing, zero or a typed amount; cash expenses in the drawer; the end-of-day report; against real PostgreSQL. */
@SuppressWarnings({"unchecked", "rawtypes"})
class DayCloseIT extends IntegrationTestBase {
  private static final String CASHIER = "cashier@vijaysupermall.local";

  private void closeAnyOpenShift(String cashier) {
    var cur = get("/api/v1/pos/shifts/current", cashier);
    if (cur.getStatusCode() == HttpStatus.OK) {
      long expected = ((Number) cur.getBody().get("expectedCashPaise")).longValue();
      assertThat(post("/api/v1/pos/shifts/close", cashier, Map.of("countedCashPaise", expected)).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
  }

  private Object cashDrawerId(String admin) {
    List<Map> items = (List<Map>) get("/api/v1/admin/money-accounts?kind=CASH&active=true", admin).getBody().get("items");
    return items.getFirst().get("id");
  }

  @Test void newDayStartsFromLastClosingZeroOrAnAmount_andTheReportListsEveryEntry() {
    String cashier = token(CASHIER);
    String admin = adminToken();
    closeAnyOpenShift(cashier);

    // zero + an addition of Rs 50
    var opened = post("/api/v1/pos/shifts/open", cashier, Map.of("openingFloatPaise", 0, "openingMode", "ZERO", "adjustmentPaise", 5000, "note", "small change"));
    assertThat(opened.getStatusCode()).as(String.valueOf(opened.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(opened.getBody()).containsEntry("openingFloat" + "Paise", 5000).containsEntry("openingMode", "ZERO").containsEntry("openingAdjustmentPaise", 5000);

    // a Rs 20 expense paid from the cash drawer lowers the cash that should be there
    var head = post("/api/v1/admin/expense-heads", admin, Map.of("name", "Tea " + UUID.randomUUID().toString().substring(0, 6)));
    var exp = post("/api/v1/admin/expenses", admin, Map.of("headId", head.getBody().get("id"), "amountPaise", 2000, "moneyAccountId", cashDrawerId(admin), "paidTo", "Tea stall"));
    assertThat(exp.getStatusCode()).as(String.valueOf(exp.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(((Number) get("/api/v1/pos/shifts/current", cashier).getBody().get("expectedCashPaise")).longValue()).isEqualTo(3000);

    // the drawer is Rs 5 short: a note is needed, then it closes
    assertThat(post("/api/v1/pos/shifts/close", cashier, Map.of("countedCashPaise", 2500)).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    var closed = post("/api/v1/pos/shifts/close", cashier, Map.of("countedCashPaise", 2500, "note", "gave too much change"));
    assertThat(closed.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(closed.getBody()).containsEntry("variancePaise", -500);

    // the new day: the options show the last closing
    Map options = get("/api/v1/pos/shifts/opening-options", cashier).getBody();
    assertThat(((Number) options.get("lastClosingPaise")).longValue()).isEqualTo(2500);
    assertThat(options).containsEntry("suggestedMode", "CARRY_FORWARD");

    // carry forward minus Rs 5 needs a reason, then works and remembers where it started
    var noNote = post("/api/v1/pos/shifts/open", cashier, Map.of("openingFloatPaise", 0, "openingMode", "CARRY_FORWARD", "adjustmentPaise", -500));
    assertThat(noNote.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    assertThat(noNote.getBody()).containsEntry("code", "OPENING_NEEDS_NOTE");
    assertThat(post("/api/v1/pos/shifts/open", cashier, Map.of("openingFloatPaise", 0, "openingMode", "CARRY_FORWARD", "adjustmentPaise", -3000, "note", "x"))
        .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(post("/api/v1/pos/shifts/open", cashier, Map.of("openingFloatPaise", 0, "openingMode", "SIDEWAYS")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    var carried = post("/api/v1/pos/shifts/open", cashier, Map.of("openingFloatPaise", 0, "openingMode", "CARRY_FORWARD", "adjustmentPaise", -500, "note", "paid the milkman"));
    assertThat(carried.getStatusCode()).as(String.valueOf(carried.getBody())).isEqualTo(HttpStatus.CREATED);
    assertThat(carried.getBody()).containsEntry("openingFloatPaise", 2000).containsEntry("previousClosingPaise", 2500).containsEntry("openingNote", "paid the milkman");

    // the day report: the expense is an entry, the totals add up, the drawer is worked out, and the text is printable
    String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
    Map report = get("/api/v1/pos/reports/day-close?date=" + today, cashier).getBody();
    List<Map> entries = (List<Map>) report.get("entries");
    assertThat(entries).anySatisfy(e -> assertThat(e).containsEntry("category", "EXPENSE").containsEntry("direction", "OUT").containsEntry("amountPaise", 2000));
    Map summary = (Map) report.get("summary");
    long in = entries.stream().filter(e -> "IN".equals(e.get("direction"))).mapToLong(e -> ((Number) e.get("amountPaise")).longValue()).sum();
    long out = entries.stream().filter(e -> "OUT".equals(e.get("direction"))).mapToLong(e -> ((Number) e.get("amountPaise")).longValue()).sum();
    assertThat(((Number) summary.get("totalInPaise")).longValue()).isEqualTo(in);
    assertThat(((Number) summary.get("totalOutPaise")).longValue()).isEqualTo(out);
    assertThat(((Number) summary.get("netPaise")).longValue()).isEqualTo(in - out);
    Map drawer = (Map) report.get("drawer");
    assertThat(((Number) drawer.get("expectedClosingPaise")).longValue())
        .isEqualTo(((Number) drawer.get("openingPaise")).longValue() + ((Number) drawer.get("cashInPaise")).longValue() - ((Number) drawer.get("cashOutPaise")).longValue());
    assertThat((List<Map>) report.get("shifts")).isNotEmpty();
    Map text = get("/api/v1/pos/reports/day-close/receipt?width=32&date=" + today, cashier).getBody();
    assertThat((String) text.get("text")).contains("DAY CLOSE REPORT").contains("MONEY OUT").contains("Tea");

    closeAnyOpenShift(cashier);
  }

  @Test void theOldOpenBodyStillWorksWithoutAnote() {
    String cashier = token(CASHIER);
    closeAnyOpenShift(cashier);
    var res = post("/api/v1/pos/shifts/open", cashier, Map.of("openingFloatPaise", 12345));
    assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(res.getBody()).containsEntry("openingFloatPaise", 12345).containsEntry("openingMode", "CUSTOM");
    closeAnyOpenShift(cashier);
  }

  @Test void reportIsForStaffOnly() {
    assertThat(get("/api/v1/pos/reports/day-close", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }
}
