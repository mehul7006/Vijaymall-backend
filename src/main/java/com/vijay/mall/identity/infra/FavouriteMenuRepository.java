package com.vijay.mall.identity.infra;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Stores each staff member's favourite menu ({@code user_favourite_menu}). */
@Repository
public class FavouriteMenuRepository {
  private final JdbcClient jdbc;

  FavouriteMenuRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  /** The user's pages in their order; empty when none were saved. */
  public List<String> find(UUID userId) {
    return jdbc.sql("select targets from user_favourite_menu where user_id = :u").param("u", userId).query(String.class).optional()
        .map(s -> s.lines().toList()).orElse(List.of());
  }

  /** Replaces the user's pages. */
  public void save(UUID userId, List<String> targets, Instant now) {
    jdbc.sql("insert into user_favourite_menu (user_id, targets, updated_at) values (:u, :t, :now) "
        + "on conflict (user_id) do update set targets = excluded.targets, updated_at = excluded.updated_at")
        .param("u", userId).param("t", String.join("\n", targets)).param("now", Timestamp.from(now)).update();
  }
}
