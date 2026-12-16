-- Barcodes made per batch for labels ("29000001-500G-VSM2027"): the scan reads them first, then the product's own barcodes.
CREATE TABLE batch_barcode (
    code        text PRIMARY KEY,
    product_id  uuid NOT NULL REFERENCES product (id) ON DELETE CASCADE,
    batch_no    text,
    expiry_date date,
    packed_on   date,
    mrp_paise   bigint,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX batch_barcode_product ON batch_barcode (product_id);
