package com.vijay.mall.label.infra;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The veg / non-veg mark of products ({@code label_product_mark}). */
@Repository
public class LabelMarkRepository {
  private final JdbcClient jdbc;

  /** Creates the repository. */
  public LabelMarkRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  /** The marks of these products. */
  public Map<UUID, String> find(Collection<UUID> productIds) {
    Map<UUID, String> out = new HashMap<>();
    jdbc.sql("select product_id, food_mark from label_product_mark where product_id in (:ids)").param("ids", productIds)
        .query((r, _) -> out.put(r.getObject("product_id", UUID.class), r.getString("food_mark"))).list();
    return out;
  }

  /** Sets a product's mark; false when there is no such product. */
  public boolean set(UUID productId, String mark, Instant now) {
    return jdbc.sql("""
            insert into label_product_mark (product_id, food_mark, updated_at)
            select id, :m, :now from product where id = :p
            on conflict (product_id) do update set food_mark = excluded.food_mark, updated_at = excluded.updated_at""")
        .param("p", productId).param("m", mark).param("now", Timestamp.from(now)).update() > 0;
  }

  /** Removes a product's mark. */
  public void clear(UUID productId) { jdbc.sql("delete from label_product_mark where product_id = :p").param("p", productId).update(); }
}
