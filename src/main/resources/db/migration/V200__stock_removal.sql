-- Stock taken off the shelf without a sale: damaged, expired, stolen, used in the shop. One row per entry, behind the "Destroyed stock" report.
-- The batch number and expiry date are read from the lot, so a corrected batch number shows here too.
CREATE TABLE stock_removal (
  id uuid PRIMARY KEY,
  lot_id uuid NOT NULL REFERENCES stock_lot(id),
  product_id uuid NOT NULL REFERENCES product(id),
  qty int NOT NULL CHECK (qty > 0),
  cost_paise bigint NOT NULL,
  cost_known boolean NOT NULL,
  reason text NOT NULL CHECK (reason IN ('DAMAGED', 'EXPIRED', 'STOLEN', 'OWN_USE', 'OTHER')),
  comment text NOT NULL DEFAULT '',
  actor_id uuid,
  created_at timestamptz NOT NULL
);
CREATE INDEX stock_removal_at ON stock_removal (created_at);
CREATE INDEX stock_removal_lot ON stock_removal (lot_id);
CREATE INDEX stock_removal_product ON stock_removal (product_id);

-- lots written off before this version (their allocation points at the lot itself)
INSERT INTO stock_removal (id, lot_id, product_id, qty, cost_paise, cost_known, reason, comment, actor_id, created_at)
SELECT gen_random_uuid(), a.lot_id, a.product_id, a.qty, a.cost_paise, l.cost_known,
       CASE WHEN l.expiry_date < (a.created_at AT TIME ZONE 'Asia/Kolkata')::date THEN 'EXPIRED' ELSE 'OTHER' END,
       COALESCE(left(g.why, 200), ''), m.actor_id, a.created_at
FROM stock_allocation a
JOIN stock_lot l ON l.id = a.lot_id
LEFT JOIN LATERAL (SELECT s.actor_id FROM stock_movement s WHERE s.product_id = a.product_id AND s.ref_id = a.lot_id AND s.reason = 'EXPIRY_WRITE_OFF'
                   ORDER BY abs(extract(epoch FROM s.created_at - a.created_at)) LIMIT 1) m ON true
LEFT JOIN LATERAL (SELECT substring(u.change FROM ' units: (.*)$') AS why FROM audit_log u
                   WHERE u.action = 'LOT_WRITE_OFF' AND u.entity_id = a.lot_id::text
                   ORDER BY abs(extract(epoch FROM u.created_at - a.created_at)) LIMIT 1) g ON true
WHERE a.ref_type = 'ADJUSTMENT' AND a.ref_id = a.lot_id;
