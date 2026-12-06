-- How a purchase return (debit note) was settled: kept as credit for the next payment to the supplier, or paid back by the supplier there
-- and then (cash, UPI, bank...). What the delivery still owed is always reduced first.
ALTER TABLE purchase_return
  ADD COLUMN settle_mode text NOT NULL DEFAULT 'CREDIT_NOTE',
  ADD COLUMN due_reduced_paise bigint, -- null: made before the settlement was recorded
  ADD COLUMN refunded_paise bigint NOT NULL DEFAULT 0,
  ADD COLUMN refund_id uuid REFERENCES supplier_refund(id);
