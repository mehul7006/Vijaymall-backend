-- Bank statement: a UPI QR or card machine whose money reaches the bank straight away (no payout file) shows its receipts in that
-- bank's book; and hand-entered movements carry a category (bank charge, interest, owner money, balance correction ...).
ALTER TABLE money_account ADD COLUMN direct_to_bank boolean NOT NULL DEFAULT false;
ALTER TABLE money_account_entry ADD COLUMN category text;
