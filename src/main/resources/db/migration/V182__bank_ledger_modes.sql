-- Bank ledger: more ways to pay a supplier from a bank account (NEFT, RTGS, IMPS), and the account a credit repayment was received in.
ALTER TABLE purchase_payment DROP CONSTRAINT purchase_payment_mode_check;
ALTER TABLE purchase_payment ADD CONSTRAINT purchase_payment_mode_check
  CHECK (mode IN ('CASH', 'UPI', 'CARD', 'BANK', 'CHEQUE', 'NEFT', 'RTGS', 'IMPS', 'CREDIT_NOTE'));
ALTER TABLE supplier_refund DROP CONSTRAINT supplier_refund_mode_check;
ALTER TABLE supplier_refund ADD CONSTRAINT supplier_refund_mode_check
  CHECK (mode IN ('CASH', 'UPI', 'CARD', 'BANK', 'CHEQUE', 'NEFT', 'RTGS', 'IMPS'));
ALTER TABLE credit_payment_line ADD COLUMN money_account_id uuid REFERENCES money_account(id);
CREATE INDEX credit_payment_line_account ON credit_payment_line (money_account_id) WHERE money_account_id IS NOT NULL;
