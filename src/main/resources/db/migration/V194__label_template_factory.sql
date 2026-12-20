-- Built-in label sizes can now be changed by the shop (what to print, size, barcode). Each keeps its settings as they came with
-- the system here, so "Reset to default" can put them back. Templates the shop made itself have none.
ALTER TABLE label_template ADD COLUMN factory text;
UPDATE label_template SET factory = json_build_object(
    'kind', kind, 'widthMm', width_mm, 'heightMm', height_mm, 'columns', sheet_columns, 'rows', sheet_rows,
    'gapXMm', gap_x_mm, 'gapYMm', gap_y_mm, 'marginLeftMm', margin_left_mm, 'marginTopMm', margin_top_mm,
    'barcodeType', barcode_type, 'fields', fields::json)::text
  WHERE built_in;
