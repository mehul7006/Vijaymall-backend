-- A second picture of a product (at most two: image_url and image_url_2). The shop swipes between them on the product page.
ALTER TABLE product ADD COLUMN image_url_2 text;
