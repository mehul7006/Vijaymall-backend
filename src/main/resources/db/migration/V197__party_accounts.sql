-- Customer and supplier accounts: receipt and payment vouchers, advances, opening balances and what is still pending on each counter bill.
-- Nothing is deleted. A voucher is the only record of its money; adjusting it against a bill (mode ADVANCE) is never money again.

-- ---------- vouchers ----------
CREATE TABLE party_voucher (
  id uuid PRIMARY KEY,
  voucher_no text NOT NULL UNIQUE,
  idem_key text UNIQUE,
  party_type text NOT NULL CHECK (party_type IN ('CUSTOMER','SUPPLIER')),
  customer_id uuid REFERENCES users(id),
  supplier_id uuid REFERENCES supplier(id),
  direction text NOT NULL CHECK (direction IN ('IN','OUT')), -- IN: received by the shop, OUT: paid by the shop
  amount_paise bigint NOT NULL CHECK (amount_paise > 0),
  mode text NOT NULL CHECK (mode IN ('CASH','UPI','CARD','BANK','CHEQUE','NEFT','RTGS','IMPS')),
  reference text NOT NULL DEFAULT '',
  money_account_id uuid REFERENCES money_account(id),
  note text NOT NULL DEFAULT '',
  at timestamptz NOT NULL, -- the date the money moved
  reversal_of uuid UNIQUE REFERENCES party_voucher(id), -- set on the entry that cancels another voucher
  cancelled_at timestamptz,
  cancelled_by uuid REFERENCES users(id),
  cancel_reason text NOT NULL DEFAULT '',
  created_by uuid REFERENCES users(id),
  created_at timestamptz NOT NULL,
  CHECK ((party_type = 'CUSTOMER' AND customer_id IS NOT NULL AND supplier_id IS NULL)
      OR (party_type = 'SUPPLIER' AND supplier_id IS NOT NULL AND customer_id IS NULL))
);
CREATE INDEX party_voucher_at ON party_voucher (at);
CREATE INDEX party_voucher_customer ON party_voucher (customer_id, at) WHERE customer_id IS NOT NULL;
CREATE INDEX party_voucher_supplier ON party_voucher (supplier_id, at) WHERE supplier_id IS NOT NULL;
CREATE INDEX party_voucher_account ON party_voucher (money_account_id, at) WHERE money_account_id IS NOT NULL;

-- Which bills a voucher was adjusted against.
CREATE TABLE party_voucher_bill (
  id uuid PRIMARY KEY,
  voucher_id uuid NOT NULL REFERENCES party_voucher(id),
  sale_id uuid REFERENCES pos_sale(id),
  purchase_id uuid REFERENCES purchase(id),
  amount_paise bigint NOT NULL CHECK (amount_paise > 0),
  CHECK ((sale_id IS NULL) <> (purchase_id IS NULL))
);
CREATE INDEX party_voucher_bill_voucher ON party_voucher_bill (voucher_id);

ALTER TABLE invoice_counter DROP CONSTRAINT invoice_counter_kind_check;
ALTER TABLE invoice_counter ADD CONSTRAINT invoice_counter_kind_check
  CHECK (kind IN ('INVOICE','CREDIT_NOTE','CREDIT_RECEIPT','RECEIPT_VOUCHER','PAYMENT_VOUCHER'));

-- ---------- customers ----------
ALTER TABLE users ADD COLUMN party_address text NOT NULL DEFAULT '';

-- Above zero the customer owes the shop (Debtor), below zero the shop holds the customer's advance (Creditor).
ALTER TABLE credit_account DROP CONSTRAINT credit_account_balance_paise_check;
ALTER TABLE credit_ledger DROP CONSTRAINT credit_ledger_balance_after_paise_check;
ALTER TABLE credit_ledger DROP CONSTRAINT credit_ledger_kind_check;
ALTER TABLE credit_ledger ADD CONSTRAINT credit_ledger_kind_check CHECK (kind IN
  ('SALE','PAYMENT','RETURN','ADJUST','OPENING','RECEIVED','PAID_OUT','ADVANCE_USED','RETURN_ADVANCE','REVERSAL'));
ALTER TABLE credit_ledger ADD COLUMN voucher_id uuid REFERENCES party_voucher(id);
CREATE UNIQUE INDEX credit_ledger_opening ON credit_ledger (user_id) WHERE kind = 'OPENING';

ALTER TABLE pos_payment DROP CONSTRAINT pos_payment_mode_check;
ALTER TABLE pos_payment ADD CONSTRAINT pos_payment_mode_check CHECK (mode IN ('CASH','UPI','CARD','CREDIT','ADVANCE'));
ALTER TABLE pos_refund_payment DROP CONSTRAINT IF EXISTS pos_refund_payment_mode_check;
ALTER TABLE pos_refund_payment ADD CONSTRAINT pos_refund_payment_mode_check CHECK (mode IN ('CASH','UPI','CARD','ADVANCE'));

-- The part of a bill sold on udhar that is still to be received.
ALTER TABLE pos_sale ADD COLUMN pending_paise bigint NOT NULL DEFAULT 0 CHECK (pending_paise >= 0);
-- Old repayments did not name a bill: they paid the oldest bills first, so what is owed today belongs to the newest ones.
WITH open_bill AS (
  SELECT s.id, s.customer_id, s.created_at,
    GREATEST(0, (SELECT COALESCE(SUM(l.delta_paise), 0) FROM credit_ledger l WHERE l.sale_id = s.id AND l.kind IN ('SALE','RETURN'))) AS owed
  FROM pos_sale s WHERE EXISTS (SELECT 1 FROM credit_ledger l WHERE l.sale_id = s.id AND l.kind = 'SALE')
), running AS (
  SELECT b.id, b.owed, a.balance_paise,
    COALESCE(SUM(b.owed) OVER (PARTITION BY b.customer_id ORDER BY b.created_at DESC, b.id DESC ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) AS newer
  FROM open_bill b JOIN credit_account a ON a.user_id = b.customer_id
)
UPDATE pos_sale s SET pending_paise = GREATEST(0, LEAST(r.owed, r.balance_paise - r.newer)) FROM running r WHERE r.id = s.id;
CREATE INDEX pos_sale_pending ON pos_sale (customer_id, created_at) WHERE pending_paise > 0;

-- ---------- suppliers ----------
-- unregistered: the supplier has no GST number. account_paise: the part of the account that is on no bill; above zero the shop owes it
-- (old balance), below zero it is an advance the shop paid. What the shop owes in all = sum(purchase.due_paise) + account_paise.
ALTER TABLE supplier
  ADD COLUMN unregistered boolean NOT NULL DEFAULT false,
  ADD COLUMN account_paise bigint NOT NULL DEFAULT 0;

CREATE TABLE supplier_account_entry (
  id uuid PRIMARY KEY,
  supplier_id uuid NOT NULL REFERENCES supplier(id),
  kind text NOT NULL CHECK (kind IN ('OPENING','ADJUST','VOUCHER','ADVANCE_USED')),
  delta_paise bigint NOT NULL CHECK (delta_paise <> 0),
  voucher_id uuid REFERENCES party_voucher(id),
  purchase_id uuid REFERENCES purchase(id),
  note text NOT NULL DEFAULT '',
  created_by uuid REFERENCES users(id),
  created_at timestamptz NOT NULL
);
CREATE INDEX supplier_account_entry_supplier ON supplier_account_entry (supplier_id, created_at);
CREATE UNIQUE INDEX supplier_account_entry_opening ON supplier_account_entry (supplier_id) WHERE kind = 'OPENING';

ALTER TABLE purchase_payment DROP CONSTRAINT purchase_payment_mode_check;
ALTER TABLE purchase_payment ADD CONSTRAINT purchase_payment_mode_check
  CHECK (mode IN ('CASH','UPI','CARD','BANK','CHEQUE','NEFT','RTGS','IMPS','CREDIT_NOTE','ADVANCE'));
-- An advance adjusted against a bill names its voucher; when that voucher is cancelled the adjustment is kept but no longer counts.
ALTER TABLE purchase_payment
  ADD COLUMN voucher_id uuid REFERENCES party_voucher(id),
  ADD COLUMN cancelled_at timestamptz;
CREATE INDEX purchase_payment_voucher ON purchase_payment (voucher_id) WHERE voucher_id IS NOT NULL;
