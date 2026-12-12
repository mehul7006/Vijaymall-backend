package com.vijay.mall.pos.infra;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Stores the WhatsApp message of each counter bill ({@code bill_message}). */
@Repository
public class BillMessageRepository {
  /**
   * One message. {@code status}: PENDING (to be sent or retried), SENT, or FAILED (given up; the admin or cashier can send again).
   * @param token the unguessable part of the public link to the bill
   */
  public record Message(UUID id, UUID saleId, String token, String mobile, String status, int attempts, String error, String providerId,
                        Instant createdAt, Instant sentAt, Instant nextTryAt) {}

  private static final String COLUMNS = "id, sale_id, token, mobile, status, attempts, error, provider_id, created_at, sent_at, next_try_at";

  private final JdbcClient jdbc;

  BillMessageRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

  private static Instant instant(ResultSet rs, String c) throws SQLException {
    Timestamp t = rs.getTimestamp(c);
    return t == null ? null : t.toInstant();
  }

  private static Timestamp ts(Instant i) { return i == null ? null : Timestamp.from(i); }

  private Message row(ResultSet rs, int i) throws SQLException {
    return new Message(rs.getObject("id", UUID.class), rs.getObject("sale_id", UUID.class), rs.getString("token"), rs.getString("mobile"),
        rs.getString("status"), rs.getInt("attempts"), rs.getString("error"), rs.getString("provider_id"), instant(rs, "created_at"),
        instant(rs, "sent_at"), instant(rs, "next_try_at"));
  }

  /** The message of a bill. */
  public Optional<Message> findBySale(UUID saleId) {
    return jdbc.sql("select " + COLUMNS + " from bill_message where sale_id = :s").param("s", saleId).query(this::row).optional();
  }

  /** The message with this public token. */
  public Optional<Message> findByToken(String token) {
    return jdbc.sql("select " + COLUMNS + " from bill_message where token = :t").param("t", token).query(this::row).optional();
  }

  /** Creates the PENDING message of a bill; false when the bill already has one (a repeat). */
  public boolean insertIfAbsent(UUID id, UUID saleId, String token, String mobile, Instant now) {
    return jdbc.sql("insert into bill_message (id, sale_id, token, mobile, status, attempts, created_at, next_try_at) "
        + "values (:id, :s, :t, :m, 'PENDING', 0, :now, :now) on conflict (sale_id) do nothing")
        .param("id", id).param("s", saleId).param("t", token).param("m", mobile).param("now", ts(now)).update() == 1;
  }

  /** Points a bill's message at a (possibly new) number and queues it again, as a fresh send. */
  public void requeue(UUID saleId, String mobile, Instant now) {
    jdbc.sql("update bill_message set mobile = :m, status = 'PENDING', attempts = 0, error = null, next_try_at = :now where sale_id = :s")
        .param("s", saleId).param("m", mobile).param("now", ts(now)).update();
  }

  /** One message as the admin list shows it, with the bill's number and total. */
  public record Listed(UUID saleId, String invoiceNo, String mobile, String status, int attempts, String error, Instant createdAt, Instant sentAt,
                       Instant nextTryAt, long totalPaise) {}

  /**
   * Messages newest first, {@code size + 1} rows so the caller can tell whether there are more. {@code status} PROBLEM = FAILED plus PENDING with an
   * error (retrying); FAILED, PENDING or SENT = that status; anything else = all.
   */
  public List<Listed> list(String status, int page, int size) {
    String where = switch (status) {
      case "PROBLEM" -> "where m.status = 'FAILED' or (m.status = 'PENDING' and m.error is not null)";
      case "FAILED", "PENDING", "SENT" -> "where m.status = '" + status + "'";
      default -> "";
    };
    return jdbc.sql("select m.sale_id, s.invoice_no, m.mobile, m.status, m.attempts, m.error, m.created_at, m.sent_at, m.next_try_at, s.total_paise "
        + "from bill_message m join pos_sale s on s.id = m.sale_id " + where + " order by m.created_at desc, m.id limit :n offset :o")
        .param("n", size + 1).param("o", (long) page * size)
        .query((rs, i) -> new Listed(rs.getObject("sale_id", UUID.class), rs.getString("invoice_no"), rs.getString("mobile"), rs.getString("status"),
            rs.getInt("attempts"), rs.getString("error"), instant(rs, "created_at"), instant(rs, "sent_at"), instant(rs, "next_try_at"),
            rs.getLong("total_paise"))).list();
  }

  /** Queues the messages of these bills again to the same number (not ones already SENT); returns how many were queued. */
  public int requeueUnsent(List<UUID> saleIds, Instant now) {
    if (saleIds.isEmpty()) return 0;
    return jdbc.sql("update bill_message set status = 'PENDING', attempts = 0, error = null, next_try_at = :now where sale_id in (:ids) and status <> 'SENT'")
        .param("ids", saleIds).param("now", ts(now)).update();
  }

  /**
   * Takes up to {@code limit} due messages until {@code lease}, so nobody else sends them. No row stays locked while WhatsApp is called; if the
   * server dies meanwhile the messages become due again when the lease ends.
   * @param saleId only the message of this bill, or null for any
   */
  public List<Message> claimDue(Instant now, Instant lease, int limit, UUID saleId) {
    return jdbc.sql("update bill_message set next_try_at = :lease where id in (select id from bill_message where status = 'PENDING' and next_try_at <= :now "
        + (saleId == null ? "" : "and sale_id = :s ") + "order by next_try_at limit :n for update skip locked) returning " + COLUMNS)
        .params(saleId == null ? Map.of() : Map.of("s", saleId)).param("now", ts(now)).param("lease", ts(lease)).param("n", limit).query(this::row).list();
  }

  /** Marks a message as delivered to WhatsApp. */
  public void markSent(UUID id, String providerId, Instant now) {
    jdbc.sql("update bill_message set status = 'SENT', attempts = attempts + 1, error = null, provider_id = :p, sent_at = :now, next_try_at = null where id = :id")
        .param("id", id).param("p", providerId).param("now", ts(now)).update();
  }

  /** Records a failed try: retry at {@code nextTryAt}, or give up (FAILED) when it is null. */
  public void markFailed(UUID id, String error, Instant nextTryAt) {
    jdbc.sql("update bill_message set status = :s, attempts = attempts + 1, error = :e, next_try_at = :n where id = :id")
        .param("id", id).param("s", nextTryAt == null ? "FAILED" : "PENDING").param("e", error).param("n", ts(nextTryAt)).update();
  }
}
