package com.vijay.mall.label.infra;

import com.vijay.mall.label.app.LabelLotSource;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Label dates and batch from the stock lots: the newest lot of the variant that still has units (else its newest lot at all), with the
 * packing date typed on the purchase line it came from. Every purchase is its own lot, so new stock never changes the dates of old stock.
 */
@Component
public class StockLabelLots implements LabelLotSource {
  private final JdbcClient jdbc;

  /** Creates the source. */
  public StockLabelLots(JdbcClient jdbc) { this.jdbc = jdbc; }

  @Override
  public Optional<LotInfo> lotFor(UUID variantId) {
    return jdbc.sql("""
            select pi.packed_on, l.expiry_date, l.batch_no
            from stock_lot l left join purchase_item pi on pi.id = l.purchase_item_id
            where l.product_id = :p
            order by (l.qty_remaining > 0) desc, l.received_at desc, l.created_at desc, l.id desc
            limit 1""")
        .param("p", variantId)
        .query((r, _) -> new LotInfo(r.getObject("packed_on", LocalDate.class), r.getObject("expiry_date", LocalDate.class),
            blankToNull(r.getString("batch_no"))))
        .optional();
  }

  @Override
  public Optional<LotDetail> lot(UUID lotId) {
    return jdbc.sql("""
            select l.product_id, pi.packed_on, l.expiry_date, l.batch_no, l.price_paise, l.mrp_paise, l.qty_remaining
            from stock_lot l left join purchase_item pi on pi.id = l.purchase_item_id where l.id = :l""")
        .param("l", lotId)
        .query((r, _) -> new LotDetail(r.getObject("product_id", UUID.class), new LotInfo(r.getObject("packed_on", LocalDate.class),
            r.getObject("expiry_date", LocalDate.class), blankToNull(r.getString("batch_no"))), (Long) r.getObject("price_paise"),
            (Long) r.getObject("mrp_paise"), r.getInt("qty_remaining")))
        .optional();
  }

  private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s; }
}
