package com.vijay.mall.catalog.domain;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.vijay.mall.common.tax.GstRateJson;
import com.vijay.mall.common.tax.ProductGst;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;

/**
 * A product as the admin screen shows it: every {@link AdminProduct} field plus the GST rate and HSN the shop saved for it.
 * {@code soldBy} is WEIGHT for loose goods, whose stock is counted in grams (ml), else UNIT.
 * {@code gstConfigured} is false when nobody saved a rate yet (the product then shows 0% and no HSN), so the screen can warn.
 */
@Schema(name = "AdminProductRow")
public record AdminProductRow(@JsonUnwrapped AdminProduct product, @GstRateJson BigDecimal gstPercent, String hsn, boolean gstConfigured,
                              String soldBy) {
    /** The product with its saved GST details. */
    public static AdminProductRow of(AdminProduct product, ProductGst gst, boolean weighed) {
        return new AdminProductRow(product, gst.gstPercent(), gst.hsn(), gst.configured(), weighed ? "WEIGHT" : "UNIT");
    }
}
