package com.vijay.mall.purchasing.infra;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Goods that left the shelf (removed, or sold and brought back damaged) with the purchase line they came from. */
@Repository
public class DamagedGoodsRepository {
  /** A stock removal; {@code purchaseItemId} is null when its batch did not come from a purchase. */
  public record Removal(UUID id, UUID lotId, UUID productId, int qty, int returnedQty, String supplierNote, UUID purchaseId, UUID purchaseItemId) {}

  /** Units taken from a lot that are still counted as sold or lost, and how many of them the purchase line can still take back. */
  public record Taken(UUID allocationId, UUID lotId, UUID productId, int qty, int returnedQty, BigDecimal unitCost, long costPaise, UUID purchaseId,
                      UUID purchaseItemId, int lineLeft) {}

  private static final String TAKEN = """
      select a.id, a.lot_id, a.product_id, a.qty, a.returned_qty, a.unit_cost, a.cost_paise, pi.purchase_id, pi.id as line_id,
        pi.qty + pi.free_qty - pi.returned_qty as line_left
      from stock_allocation a join stock_lot l on l.id = a.lot_id join purchase_item pi on pi.id = l.purchase_item_id
      where a.returned_qty < a.qty and\s""";

  private final JdbcClient jdbc;

  DamagedGoodsRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  /** A removal, locked until the transaction ends. */
  public Optional<Removal> lockRemoval(UUID id) {
    return jdbc.sql("""
        select s.*, pi.purchase_id, pi.id as line_id from stock_removal s join stock_lot l on l.id = s.lot_id
        left join purchase_item pi on pi.id = l.purchase_item_id where s.id = :id for update of s""").param("id", id)
        .query((r, i) -> new Removal(id, r.getObject("lot_id", UUID.class), r.getObject("product_id", UUID.class), r.getInt("qty"),
            r.getInt("returned_qty"), r.getString("supplier_note"), r.getObject("purchase_id", UUID.class), r.getObject("line_id", UUID.class))).optional();
  }

  /** What a removal took (lots written off before removals had a number of their own point at the lot). */
  public List<Taken> takenByRemoval(Removal s) {
    return taken(jdbc.sql(TAKEN + "a.ref_type = 'ADJUSTMENT' and a.lot_id = :l and a.ref_id in (:s, :l) order by (a.ref_id = :s) desc, a.created_at, a.id for update of a")
        .param("l", s.lotId()).param("s", s.id()));
  }

  /** What the bill or order lines behind a customer's return took of a product. */
  public List<Taken> takenByCustomerReturn(UUID returnId, UUID productId) {
    return taken(jdbc.sql(TAKEN + """
        a.product_id = :p and ((a.ref_type = 'POS_SALE_ITEM' and a.ref_id in (select sale_item_id from pos_return_item where return_id = :r))
          or (a.ref_type = 'ORDER_ITEM' and a.ref_id in (select order_item_id from order_return_item where return_id = :r)))
        order by a.created_at, a.id for update of a""").param("p", productId).param("r", returnId));
  }

  private static List<Taken> taken(JdbcClient.StatementSpec q) {
    return q.query((r, i) -> new Taken(r.getObject("id", UUID.class), r.getObject("lot_id", UUID.class), r.getObject("product_id", UUID.class),
        r.getInt("qty"), r.getInt("returned_qty"), r.getBigDecimal("unit_cost"), r.getLong("cost_paise"), r.getObject("purchase_id", UUID.class),
        r.getObject("line_id", UUID.class), r.getInt("line_left"))).list();
  }

  /** Moves units from "sold or lost" to "returned to the supplier"; the lot keeps its count, the units are not in the shop. */
  public void moveToSupplier(Taken t, int qty, long costPaise, UUID returnId, Instant now) {
    jdbc.sql("update stock_allocation set returned_qty = returned_qty + :q, returned_cost_paise = returned_cost_paise + :c where id = :id")
        .param("q", qty).param("c", costPaise).param("id", t.allocationId()).update();
    jdbc.sql("""
        insert into stock_allocation (id, lot_id, product_id, ref_type, ref_id, qty, unit_cost, cost_paise, created_at)
        values (gen_random_uuid(), :l, :p, 'PURCHASE_RETURN', :r, :q, :u, :c, :at)""")
        .param("l", t.lotId()).param("p", t.productId()).param("r", returnId).param("q", qty).param("u", t.unitCost()).param("c", costPaise)
        .param("at", Sql.ts(now)).update();
  }

  /** Notes on a removal how much of it went to the supplier. */
  public void markRemoval(UUID id, int qty, long costPaise, String noteNo) {
    jdbc.sql("""
        update stock_removal set returned_qty = returned_qty + :q, returned_cost_paise = returned_cost_paise + :c,
          supplier_note = case when supplier_note = '' then :n else supplier_note || ', ' || :n end where id = :id""")
        .param("q", qty).param("c", costPaise).param("n", noteNo).param("id", id).update();
  }
}
