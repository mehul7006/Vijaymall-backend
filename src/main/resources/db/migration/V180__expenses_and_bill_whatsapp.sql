-- Other expenses (rent, electricity, salary...) and WhatsApp bill messages.
--
-- expense_head: the admin's list of expense kinds ("Rent", "Electricity"...). A head is switched off, never deleted, once used.
-- expense: one payment out of the shop. It is paid from a CASH or BANK money account; a matching OUT row in money_account_entry
--   (source_type EXPENSE, source_id = expense id) is what lowers that account's balance and shows in its book. Voiding an expense
--   adds an IN row (source_type EXPENSE_VOID) instead of deleting anything, so the book keeps its history.
-- bill_message: one WhatsApp message per counter bill. token is the unguessable part of the public link to the bill.
CREATE TABLE expense_head (
  id          uuid PRIMARY KEY,
  name        text        NOT NULL CHECK (length(name) BETWEEN 1 AND 60),
  active      boolean     NOT NULL DEFAULT true,
  created_at  timestamptz NOT NULL
);
CREATE UNIQUE INDEX expense_head_name ON expense_head (lower(name));

INSERT INTO expense_head (id, name, created_at) VALUES
  (gen_random_uuid(), 'Rent', now()), (gen_random_uuid(), 'Electricity', now()), (gen_random_uuid(), 'Salary', now()),
  (gen_random_uuid(), 'Transport', now()), (gen_random_uuid(), 'Repairs', now()), (gen_random_uuid(), 'Tea and refreshments', now()),
  (gen_random_uuid(), 'Other', now());

CREATE TABLE expense (
  id               uuid PRIMARY KEY,
  head_id          uuid        NOT NULL REFERENCES expense_head(id),
  amount_paise     bigint      NOT NULL CHECK (amount_paise > 0),
  money_account_id uuid        NOT NULL REFERENCES money_account(id),
  paid_at          timestamptz NOT NULL,
  paid_to          text        NOT NULL DEFAULT '',
  reference        text        NOT NULL DEFAULT '',
  note             text        NOT NULL DEFAULT '',
  created_by       uuid,
  created_at       timestamptz NOT NULL,
  voided_at        timestamptz,
  void_reason      text
);
CREATE INDEX expense_paid_at ON expense (paid_at DESC);
CREATE INDEX expense_head_paid ON expense (head_id, paid_at DESC);
CREATE INDEX expense_account_paid ON expense (money_account_id, paid_at DESC);

CREATE TABLE bill_message (
  id           uuid PRIMARY KEY,
  sale_id      uuid        NOT NULL UNIQUE REFERENCES pos_sale(id),
  token        text        NOT NULL UNIQUE,
  mobile       text        NOT NULL,
  status       text        NOT NULL CHECK (status IN ('PENDING','SENT','FAILED')),
  attempts     int         NOT NULL DEFAULT 0,
  error        text,
  provider_id  text,
  created_at   timestamptz NOT NULL,
  sent_at      timestamptz,
  next_try_at  timestamptz
);
CREATE INDEX bill_message_due ON bill_message (next_try_at) WHERE status <> 'SENT';
