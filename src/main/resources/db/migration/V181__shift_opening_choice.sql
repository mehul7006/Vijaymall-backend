-- How a shift's opening cash was chosen when the cashier started the new day.
--   opening_mode: CARRY_FORWARD (start from the last closing), ZERO (start from nothing) or CUSTOM (a typed amount).
--   opening_base_paise: the amount the mode started from (last closing, 0, or the typed amount).
--   opening_adjustment_paise: an addition (+) or deduction (-) put on top of the base. opening_float_paise = base + adjustment.
--   previous_closing_paise: the counted cash of the last closed shift when this one opened (null for the very first shift).
--   opening_note: the reason, required when the opening float is not the same as the previous closing.
ALTER TABLE pos_shift
  ADD COLUMN opening_mode text NOT NULL DEFAULT 'CUSTOM' CHECK (opening_mode IN ('CARRY_FORWARD','ZERO','CUSTOM')),
  ADD COLUMN opening_base_paise bigint,
  ADD COLUMN opening_adjustment_paise bigint NOT NULL DEFAULT 0,
  ADD COLUMN previous_closing_paise bigint,
  ADD COLUMN opening_note text NOT NULL DEFAULT '';
CREATE INDEX pos_shift_closed ON pos_shift (closed_at DESC) WHERE closed_at IS NOT NULL;
