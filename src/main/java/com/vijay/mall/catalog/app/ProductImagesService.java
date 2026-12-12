package com.vijay.mall.catalog.app;

import com.vijay.mall.common.error.ApiException;
import com.vijay.mall.common.live.LiveEvents;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The pictures of a product: at most {@value #MAX} — the main picture ({@code image_url}, the one shown in lists) and a second one
 * ({@code image_url_2}). Both are kept on every pack of the product, the way the admin screen uploads the main picture.
 */
@Service
public class ProductImagesService {
  /** Most pictures a product may have. */
  public static final int MAX = 2;

  /** The pictures of a product, main first (0 to 2 of them). */
  @Schema(name = "ProductImages")
  public record Images(UUID productId, List<String> images) {}

  private record Row(UUID id, String main, String second) {}

  private final JdbcClient jdbc;
  private final Clock clock;
  private LiveEvents live;

  /** Creates the service. */
  public ProductImagesService(JdbcClient jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** Optional (plain unit tests run without it): tells open screens the catalog changed. */
  @Autowired(required = false)
  void setLive(LiveEvents live) { this.live = live; }

  /**
   * The pictures of a pack: its own, or else those of the first pack of the same product that has them.
   * @param onlyShown true for the shop: an inactive product answers 404
   */
  public Images images(UUID id, boolean onlyShown) {
    List<Row> rows = members(id, onlyShown);
    Row own = rows.stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
    if (own == null) throw ApiException.notFound("Product");
    Row src = has(own.main()) || has(own.second()) ? own : rows.stream().filter(r -> has(r.main()) || has(r.second())).findFirst().orElse(own);
    List<String> out = new ArrayList<>();
    if (has(src.main())) out.add(src.main());
    if (has(src.second()) && !src.second().equals(src.main())) out.add(src.second());
    return new Images(id, out);
  }

  /**
   * Stores an uploaded picture as the second one on every pack of the product. With no main picture yet it becomes the main one,
   * so a product never has a second picture without a first.
   */
  @Transactional
  public Images setSecond(UUID id, String url) {
    Images now = images(id, false);
    String column = now.images().isEmpty() ? "image_url" : "image_url_2";
    jdbc.sql("update product set " + column + " = :url, updated_at = :now where product_group_id = (select product_group_id from product where id = :id)")
        .param("url", url).param("now", Timestamp.from(clock.instant())).param("id", id).update();
    changed();
    return images(id, false);
  }

  /**
   * Removes picture {@code slot} (1 = main, 2 = second) from every pack of the product. Removing the main picture moves the second
   * one up, so the shop lists still show a picture.
   */
  @Transactional
  public Images remove(UUID id, int slot) {
    if (slot != 1 && slot != 2) throw ApiException.validation("slot", "must be 1 or 2");
    images(id, false);
    String set = slot == 2 ? "image_url_2 = null" : "image_url = image_url_2, image_url_2 = null";
    jdbc.sql("update product set " + set + ", updated_at = :now where product_group_id = (select product_group_id from product where id = :id)")
        .param("now", Timestamp.from(Instant.now(clock))).param("id", id).update();
    changed();
    return images(id, false);
  }

  private List<Row> members(UUID id, boolean onlyShown) {
    return jdbc.sql("""
        select p.id, p.image_url, p.image_url_2 from product p
        where p.product_group_id = (select x.product_group_id from product x where x.id = :id) and (:all or p.active or p.id = :id)
          and (:all or exists (select 1 from product y where y.id = :id and y.active))
        order by p.variant_order, p.price_paise, p.id
        """).param("id", id).param("all", !onlyShown)
        .query((rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getString("image_url"), rs.getString("image_url_2"))).list();
  }

  private static boolean has(String s) { return s != null && !s.isBlank(); }

  private void changed() { if (live != null) live.catalog(); }
}
