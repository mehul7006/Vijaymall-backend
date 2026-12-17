-- Refer and earn: the admin decides whether the coins wait for the friend's first delivered order (true, as before) or are given at sign-up.
ALTER TABLE referral_setting ADD COLUMN require_first_order boolean NOT NULL DEFAULT true;
