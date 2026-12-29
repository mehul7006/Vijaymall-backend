-- Goods already taken off the shelf (removed as damaged or expired, or brought back damaged by a customer) can go back to the supplier:
-- the loss is taken back and a debit note is made. supplier_note holds the debit note number(s).
ALTER TABLE stock_removal ADD COLUMN returned_qty int NOT NULL DEFAULT 0;
ALTER TABLE stock_removal ADD COLUMN returned_cost_paise bigint NOT NULL DEFAULT 0;
ALTER TABLE stock_removal ADD COLUMN supplier_note text NOT NULL DEFAULT '';
ALTER TABLE stock_removal ADD CONSTRAINT stock_removal_returned CHECK (returned_qty >= 0 AND returned_qty <= qty);
ALTER TABLE defective_stock ADD COLUMN supplier_note text NOT NULL DEFAULT '';
-- the part of a debit note taken off other unpaid bills of the same supplier when it was made
ALTER TABLE purchase_return ADD COLUMN adjusted_paise bigint NOT NULL DEFAULT 0;
