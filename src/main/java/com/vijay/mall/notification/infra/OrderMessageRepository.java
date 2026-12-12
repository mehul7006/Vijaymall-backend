package com.vijay.mall.notification.infra;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Stores the WhatsApp messages about online orders ({@code order_message}). */
@Repository
public class OrderMessageRepository {
  /** What a message needs to know about an order; {@code address} is the JSON snapshot of the delivery address, null for a pickup order. */
  public record Order(UUID id, String orderNo, String fulfilment, String status, long totalPaise, String address, String mobile) {}

  /** A message to be written. */
  public record NewMessage(UUID orderId, String event, String ref, String mobile, String orderNo, String statusText, long totalPaise) {}

  /** One message; {@code status} is PENDING (waiting or retrying), SENT or FAILED (given up, the admin can send it again). */
  public record Message(UUID id, UUID orderId, String event, String mobile, String orderNo, String statusText, long totalPaise, String status, int attempts,
                        String error, Instant createdAt, Instant sentAt, Instant nextTryAt) {}

  private static final String COLUMNS = "id, order_id, event, mobile, order_no, status_text, total_paise, status, attempts, error, created_at, sent_at, next_try_at";

  private final JdbcClient jdbc;

  OrderMessageRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  private static Instant instant(ResultSet rs, String c) throws SQLException {
    Timestamp t = rs.getTimestamp(c);
    return t == null ? null : t.toInstant();
  }

  private static Timestamp ts(Instant i) { return i == null ? null : Timestamp.from(i); }

  private static Message row(ResultSet rs, int i) throws SQLException {
    return new Message(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class), rs.getString("event"), rs.getString("mobile"), rs.getString("order_no"),
        rs.getString("status_text"), rs.getLong("total_paise"), rs.getString("status"), rs.getInt("attempts"), rs.getString("error"), instant(rs, "created_at"),
        instant(rs, "sent_at"), instant(rs, "next_try_at"));
  }

  /** The order with its customer's number. */
  public Optional<Order> order(UUID id) {
    return jdbc.sql("select o.id, o.order_no, o.fulfilment, o.status, o.total_paise, o.address_snapshot::text as address, u.mobile "
        + "from orders o join users u on u.id = o.user_id where o.id = :id")
        .param("id", id).query((rs, _) -> new Order(rs.getObject("id", UUID.class), rs.getString("order_no"), rs.getString("fulfilment"), rs.getString("status"),
            rs.getLong("total_paise"), rs.getString("address"), rs.getString("mobile"))).optional();
  }

  /** Queues a message; false when the order already has this one. */
  public boolean insertIfAbsent(NewMessage m, Instant now) {
    return jdbc.sql("insert into order_message (id, order_id, event, ref, mobile, order_no, status_text, total_paise, status, created_at, next_try_at) "
        + "values (:id, :o, :e, :r, :m, :no, :t, :p, 'PENDING', :now, :now) on conflict (order_id, event, ref) do nothing")
        .param("id", UUID.randomUUID()).param("o", m.orderId()).param("e", m.event()).param("r", m.ref()).param("m", m.mobile()).param("no", m.orderNo())
        .param("t", m.statusText()).param("p", m.totalPaise()).param("now", ts(now)).update() == 1;
  }

  /** Messages newest first, {@code size + 1} rows; {@code status} as in the counter bill list (PROBLEM = FAILED, or PENDING after an error). */
  public List<Message> list(String status, int page, int size) {
    String where = switch (status) {
      case "PROBLEM" -> "where status = 'FAILED' or (status = 'PENDING' and error is not null)";
      case "FAILED" -> "where status = 'FAILED'";
      case "PENDING" -> "where status = 'PENDING'";
      case "SENT" -> "where status = 'SENT'";
      default -> "";
    };
    return jdbc.sql("select " + COLUMNS + " from order_message " + where + " order by created_at desc, id limit :n offset :o")
        .param("n", size + 1).param("o", (long) page * size).query(OrderMessageRepository::row).list();
  }

  /** Queues these messages again (not ones already SENT). Their age starts anew, so an old one is not given up at once. */
  public int requeueUnsent(List<UUID> ids, Instant now) {
    return jdbc.sql("update order_message set status = 'PENDING', attempts = 0, error = null, created_at = :now, next_try_at = :now "
        + "where id in (:ids) and status <> 'SENT'").param("ids", ids).param("now", ts(now)).update();
  }

  /** Gives up on messages queued before {@code before}: news that old would only confuse the customer. */
  public int expire(Instant before) {
    return jdbc.sql("update order_message set status = 'FAILED', next_try_at = null, error = coalesce(error || '. ', '') || 'Not sent in time' "
        + "where status = 'PENDING' and created_at < :b").param("b", ts(before)).update();
  }

  /**
   * Takes up to {@code limit} due messages for this server until {@code lease}. Nothing stays locked while they are sent; if the server dies
   * meanwhile they become due again when the lease ends.
   */
  public List<Message> claimDue(Instant now, Instant lease, int limit) {
    return jdbc.sql("update order_message set next_try_at = :lease where id in (select id from order_message where status = 'PENDING' and next_try_at <= :now "
        + "order by next_try_at limit :n for update skip locked) returning " + COLUMNS)
        .param("now", ts(now)).param("lease", ts(lease)).param("n", limit).query(OrderMessageRepository::row).list();
  }

  /** Marks a message as accepted by WhatsApp. */
  public void markSent(UUID id, String providerId, Instant now) {
    jdbc.sql("update order_message set status = 'SENT', attempts = attempts + 1, error = null, provider_id = :p, sent_at = :now, next_try_at = null where id = :id")
        .param("id", id).param("p", providerId).param("now", ts(now)).update();
  }

  /** Records a failed try: again at {@code nextTryAt}, or given up when it is null. */
  public void markFailed(UUID id, String error, Instant nextTryAt) {
    jdbc.sql("update order_message set status = :s, attempts = attempts + 1, error = :e, next_try_at = :n where id = :id")
        .param("id", id).param("s", nextTryAt == null ? "FAILED" : "PENDING").param("e", error).param("n", ts(nextTryAt), java.sql.Types.TIMESTAMP).update();
  }
}
