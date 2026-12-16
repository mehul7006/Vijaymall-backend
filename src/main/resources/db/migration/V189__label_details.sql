-- Packing date of each purchased line (printed as PKD on labels; each purchase keeps its own batch, packing and expiry dates).
ALTER TABLE purchase_item ADD COLUMN packed_on date;

-- Veg / non-veg mark printed on a product's labels ("PURE VEG").
CREATE TABLE label_product_mark (
    product_id  uuid PRIMARY KEY REFERENCES product (id) ON DELETE CASCADE,
    food_mark   text NOT NULL CHECK (food_mark IN ('VEG', 'NON_VEG')),
    updated_at  timestamptz NOT NULL
);

-- The ready-made 100 x 50 mm roll prints the packing date, best before and batch (each from the newest purchase of the item).
UPDATE label_template
SET fields = '{"shopName":false,"productName":"EN","packSize":true,"mrp":true,"price":true,"packedOn":true,"bestBefore":true,"batchNo":true,"pricePerUnit":false,"fontSize":9,"alignment":"CENTER","repackedBy":true,"mobile":true,"fssai":true,"foodMark":true,"logo":true}',
    updated_at = now()
WHERE id = '00000000-0000-0000-0000-00000000a005' AND built_in;

-- Shop details printed on packed-goods labels: the food licence and the area after the shop name ("Repacked By : VIJAY SUPER MALL, ODHAV").
ALTER TABLE shop_setting ADD COLUMN fssai_licence text NOT NULL DEFAULT '';
ALTER TABLE shop_setting ADD COLUMN area text NOT NULL DEFAULT '';
