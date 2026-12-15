package com.vijay.mall.pos.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.common.tax.GstRates;
import com.vijay.mall.pos.domain.PosRecords.PaymentRecord;
import com.vijay.mall.pos.domain.PosRecords.SaleItemRecord;
import com.vijay.mall.pos.domain.PosRecords.SaleRecord;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PrintedBillTest {
  private static final PrintedBill.Shop SHOP = new PrintedBill.Shop("SHOP", "Road", "a@b.in", "90", "", "Terms", "Thanks");

  private static SaleItemRecord item(UUID product, SoldBy by, int qty, long price, long discount, int gst, long taxable, long half, Long mrp) {
    long line = by.lineAmount(price, qty);
    return new SaleItemRecord(UUID.randomUUID(), product, "Item", by, qty, price, line, discount, line - discount, GstRates.of(gst), "",
        taxable, half, half, 0, 0, null, mrp);
  }

  @Test void grossIsAtMrp_savingsIncludeDiscounts_andGstIsPerRate() {
    UUID old = UUID.randomUUID();
    var items = List.of(
        item(UUID.randomUUID(), SoldBy.UNIT, 2, 113000, 0, 0, 226000, 0, 150000L),
        item(UUID.randomUUID(), SoldBy.WEIGHT, 1500, 10000, 500, 5, 13810, 345, 12000L),
        item(old, SoldBy.UNIT, 1, 5250, 0, 5, 5000, 125, null), // stored before the MRP was kept: 60.00 today
        item(UUID.randomUUID(), SoldBy.UNIT, 1, 1000, 0, 0, 1000, 0, 0L)); // no MRP: counts at its price
    long net = 226000 + 14500 + 5250 + 1000;
    var sale = new SaleRecord(UUID.randomUUID(), "VSM/1", UUID.randomUUID(), null, null, net + 500, null, 0, 0, 0, net + 50, 0, 0, 0, 0, null, 0,
        Instant.parse("2026-12-13T15:30:04Z"), items, List.of(new PaymentRecord("CASH", net + 50, "")), "CASH", 500, "", null, 50);
    PrintedBill b = PrintedBill.of(sale, SHOP, sale.createdAt().atZone(ZoneId.of("Asia/Kolkata")), "Asha", "VASANTBHAI", "Ahmedabad", Map.of(old, 6000L));
    assertThat(b.date()).isEqualTo("13-12-2026");
    assertThat(b.time()).isEqualTo("09:00:04 PM");
    assertThat(b.lines()).extracting(PrintedBill.Line::mrpPaise).containsExactly(150000L, 12000L, 6000L, 1000L);
    assertThat(b.grossPaise()).isEqualTo(300000 + 18000 + 6000 + 1000);
    assertThat(b.netPaise()).isEqualTo(net);
    assertThat(b.savingsPaise()).isEqualTo(b.grossPaise() - net);
    assertThat(b.discountPaise()).isEqualTo(500);
    assertThat(b.payablePaise()).isEqualTo(net + 50);
    assertThat(b.taxes()).hasSize(2);
    assertThat(b.taxes().get(0).taxablePaise()).isEqualTo(227000);
    assertThat(b.taxes().get(1)).satisfies(t -> {
      assertThat(t.taxablePaise()).isEqualTo(18810);
      assertThat(t.totalPaise()).isEqualTo(14500 + 5250);
    });
  }
}
