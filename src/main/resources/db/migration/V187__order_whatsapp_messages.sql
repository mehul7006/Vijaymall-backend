-- WhatsApp messages about online orders (placed, confirmed, packed, out for delivery, delivered, cancelled, return accepted).
-- One row per message. An order gets each kind of message once: moving an order back and forth does not repeat it. Returns can happen
-- more than once on one order, so they carry the id of their event in ref; every other kind has ref ''.
CREATE TABLE order_message (
  id           uuid PRIMARY KEY,
  order_id     uuid        NOT NULL REFERENCES orders(id),
  event        text        NOT NULL,
  ref          text        NOT NULL DEFAULT '',
  mobile       text        NOT NULL,
  order_no     text        NOT NULL,
  status_text  text        NOT NULL,
  total_paise  bigint      NOT NULL,
  status       text        NOT NULL CHECK (status IN ('PENDING','SENT','FAILED')),
  attempts     int         NOT NULL DEFAULT 0,
  error        text,
  provider_id  text,
  created_at   timestamptz NOT NULL,
  sent_at      timestamptz,
  next_try_at  timestamptz,
  UNIQUE (order_id, event, ref)
);
CREATE INDEX order_message_due ON order_message (next_try_at) WHERE status = 'PENDING';
CREATE INDEX order_message_created ON order_message (created_at DESC);
