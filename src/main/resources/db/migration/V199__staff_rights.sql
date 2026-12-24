-- Cashier rights the admin gave or took away. Only the difference from the built-in rights (StaffRight) is kept, as right names separated by
-- spaces, so a right that is added in a later version starts with its built-in setting.
CREATE TABLE staff_right (
  user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  added text NOT NULL,
  removed text NOT NULL,
  updated_by uuid,
  updated_at timestamptz NOT NULL
);
