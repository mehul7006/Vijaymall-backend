-- The MRP each item had when it was sold: the printed bill shows it and what the customer saved. Null for bills from before this.
ALTER TABLE pos_sale_item ADD COLUMN mrp_paise bigint;

-- Ready-made label sizes the shop uses: the 34 x 20 mm roll with 3 stickers across, the 100 x 50 mm roll, and three more A4 sticker sheets.
INSERT INTO label_template (id, name, kind, width_mm, height_mm, sheet_columns, sheet_rows, gap_x_mm, gap_y_mm, margin_left_mm, margin_top_mm, barcode_type, fields, built_in) VALUES
 ('00000000-0000-0000-0000-00000000a004', '34 x 20 mm roll, 3 across', 'THERMAL', 34, 20, 3, 1, 0, 0, 0, 0, 'EAN13',
  '{"shopName":false,"productName":"EN","packSize":true,"mrp":true,"price":true,"packedOn":false,"bestBefore":false,"batchNo":false,"pricePerUnit":false,"fontSize":7,"alignment":"CENTER"}', true),
 ('00000000-0000-0000-0000-00000000a005', '100 x 50 mm roll', 'THERMAL', 100, 50, 1, 1, 0, 0, 0, 0, 'EAN13',
  '{"shopName":false,"productName":"EN","packSize":true,"mrp":true,"price":true,"packedOn":false,"bestBefore":false,"batchNo":false,"pricePerUnit":false,"fontSize":14,"alignment":"CENTER"}', true),
 ('00000000-0000-0000-0000-00000000a006', 'A4 sheet 4 x 21', 'SHEET', 46, 11.1, 4, 21, 4.7, 1.6, 5.95, 15.95, 'EAN13',
  '{"shopName":false,"productName":"EN","packSize":true,"mrp":true,"price":true,"packedOn":false,"bestBefore":false,"batchNo":false,"pricePerUnit":false,"fontSize":5,"alignment":"CENTER"}', true),
 ('00000000-0000-0000-0000-00000000a007', 'A4 sheet 5 x 13', 'SHEET', 38.1, 21.2, 5, 13, 2.5, 0, 4.75, 10.7, 'EAN13',
  '{"shopName":false,"productName":"EN","packSize":true,"mrp":true,"price":true,"packedOn":false,"bestBefore":false,"batchNo":false,"pricePerUnit":false,"fontSize":7,"alignment":"CENTER"}', true),
 ('00000000-0000-0000-0000-00000000a008', 'A4 sheet 4 x 12', 'SHEET', 48, 24, 4, 12, 0, 0, 9, 4.5, 'EAN13',
  '{"shopName":false,"productName":"EN","packSize":true,"mrp":true,"price":true,"packedOn":false,"bestBefore":false,"batchNo":false,"pricePerUnit":false,"fontSize":7,"alignment":"CENTER"}', true)
ON CONFLICT DO NOTHING;
