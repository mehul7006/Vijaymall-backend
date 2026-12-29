package com.vijay.mall.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Stock of loose goods is counted in grams and must read as kg. */
class StockQuantityTest {
  @Test
  void weighedGoodsReadInKilogramsOrLitres() {
    assertThat(StockQuantity.text(100000, "kg")).isEqualTo("100 kg");
    assertThat(StockQuantity.text(98750, "kg")).isEqualTo("98.75 kg");
    assertThat(StockQuantity.text(750, "g")).isEqualTo("750 g");
    assertThat(StockQuantity.text(-1250, "kg")).isEqualTo("-1.25 kg");
    assertThat(StockQuantity.text(2500, "L")).isEqualTo("2.5 L");
    assertThat(StockQuantity.text(0, "ml")).isEqualTo("0 ml");
  }

  @Test
  void countedGoodsStayAPlainNumber() {
    assertThat(StockQuantity.text(58, null)).isEqualTo("58");
    assertThat(StockQuantity.cell(58, null)).isEqualTo(58L);
    assertThat(StockQuantity.cell(58000, "kg")).isEqualTo("58 kg");
  }

  @Test
  void piecesAndWeightAreNotAddedTogether() {
    assertThat(StockQuantity.total(12, 0)).isEqualTo(12L);
    assertThat(StockQuantity.total(0, 100000)).isEqualTo("100 kg");
    assertThat(StockQuantity.total(12, 2500)).isEqualTo("12 + 2.5 kg");
  }
}
