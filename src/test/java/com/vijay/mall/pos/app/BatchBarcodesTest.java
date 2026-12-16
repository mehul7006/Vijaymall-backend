package com.vijay.mall.pos.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.vijay.mall.pos.app.BatchBarcodes.Part;
import com.vijay.mall.pos.app.BatchBarcodes.Source;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class BatchBarcodesTest {
  private final Source walnut = new Source("1629", "250 g", "vsm/2027", LocalDate.of(2027, 11, 1), LocalDate.of(2026, 11, 2), 45000);

  @Test void theAdminPicksThePartsAndTheirOrder() {
    assertThat(BatchBarcodes.compose(BatchBarcodes.DEFAULT_PARTS, walnut)).isEqualTo("1629-250G-VSM2027");
    assertThat(BatchBarcodes.compose(List.of(Part.BATCH, Part.PRODUCT), walnut)).isEqualTo("VSM2027-1629");
    assertThat(BatchBarcodes.compose(List.of(Part.PRODUCT, Part.EXPIRY, Part.PACKED, Part.MRP), walnut)).isEqualTo("1629-271101-261102-450");
  }

  @Test void emptyPartsAreLeftOutAndOnlyCapitalsAndDigitsAreKept() {
    var noBatch = new Source("1629", "ઘી", null, null, null, 0);
    assertThat(BatchBarcodes.compose(List.of(Part.PRODUCT, Part.VARIANT, Part.BATCH, Part.MRP), noBatch)).isEqualTo("1629");
    assertThat(BatchBarcodes.clean("a b-c/9", 10)).isEqualTo("ABC9");
    assertThat(BatchBarcodes.compose(List.of(Part.PRODUCT, Part.BATCH),
        new Source("2900000000018", "", "X".repeat(30), null, null, 0)).length()).isLessThanOrEqualTo(BatchBarcodes.MAX_LENGTH);
  }

  @Test void partsTextIsReadLeniently() {
    assertThat(BatchBarcodes.parseParts("batch, mrp; nonsense PRODUCT")).containsExactly(Part.BATCH, Part.MRP, Part.PRODUCT);
    assertThat(BatchBarcodes.parseParts("")).isEqualTo(BatchBarcodes.DEFAULT_PARTS);
    assertThat(BatchBarcodes.parseParts("x,y")).isEqualTo(BatchBarcodes.DEFAULT_PARTS);
  }
}
