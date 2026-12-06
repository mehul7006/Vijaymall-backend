-- Notifications Paytm sends to us (payment status, refund, ARN, dispute...), kept exactly as received.
-- event_key is the SHA-256 of the raw body: a delivery Paytm repeats is recognised and not applied twice.
-- verified says whether the checksum was right; an unverified one is kept for diagnosis and never applied.
-- applied says what we did with it: NONE, RECHECKED (we re-asked Paytm about the payment), RECORDED (linked, nothing changed),
-- REFUND_ISSUED (a queued refund of ours was confirmed), REFUND_FAILED_NOTED, UNMATCHED, IGNORED or ERROR (applying failed;
-- polling and our own queue still settle the record).
CREATE TABLE paytm_notification (
  id            uuid PRIMARY KEY,
  event_key     text        NOT NULL,
  kind          text        NOT NULL,
  order_id      text,
  txn_id        text,
  status        text,
  amount_paise  bigint,
  verified      boolean     NOT NULL,
  applied       text        NOT NULL,
  linked_type   text,
  linked_id     uuid,
  raw           text        NOT NULL,
  received_at   timestamptz NOT NULL,
  CONSTRAINT paytm_notification_event_unique UNIQUE (event_key)
);
CREATE INDEX paytm_notification_received_idx ON paytm_notification (received_at DESC);
CREATE INDEX paytm_notification_order_idx ON paytm_notification (order_id);
