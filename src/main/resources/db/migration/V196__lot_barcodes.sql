-- A barcode printed for one purchase lot ("price batch"): scanning it bills that lot's own selling price. The price printed on the
-- label is kept for lots that have no price of their own.
ALTER TABLE batch_barcode ADD COLUMN lot_id uuid REFERENCES stock_lot (id) ON DELETE CASCADE;
ALTER TABLE batch_barcode ADD COLUMN price_paise bigint;
CREATE INDEX batch_barcode_lot ON batch_barcode (lot_id) WHERE lot_id IS NOT NULL;
