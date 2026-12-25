-- Favourite menu: the admin pages each staff member picked for the quick menu in the top bar, one page route per line, in the order shown.
CREATE TABLE user_favourite_menu (
  user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  targets text NOT NULL,
  updated_at timestamptz NOT NULL
);
