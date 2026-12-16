-- Refer and earn (mobile app): one settings row the admin changes, each customer's own code, and who brought whom.
CREATE TABLE referral_setting (
    id              int PRIMARY KEY CHECK (id = 1),
    enabled         boolean NOT NULL DEFAULT false,
    referrer_coins  int     NOT NULL DEFAULT 50 CHECK (referrer_coins BETWEEN 0 AND 100000),
    referee_coins   int     NOT NULL DEFAULT 25 CHECK (referee_coins BETWEEN 0 AND 100000),
    min_order_paise bigint  NOT NULL DEFAULT 20000 CHECK (min_order_paise >= 0),
    max_per_month   int     NOT NULL DEFAULT 10 CHECK (max_per_month BETWEEN 0 AND 1000),
    join_days       int     NOT NULL DEFAULT 7 CHECK (join_days BETWEEN 1 AND 365),
    welcome_coins   int     NOT NULL DEFAULT 0 CHECK (welcome_coins BETWEEN 0 AND 100000),
    updated_at      timestamptz NOT NULL DEFAULT now()
);
INSERT INTO referral_setting (id) VALUES (1);

CREATE TABLE referral_code (
    user_id    uuid PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    code       text NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE referral (
    id             uuid PRIMARY KEY,
    referee_id     uuid NOT NULL UNIQUE REFERENCES users (id) ON DELETE CASCADE,
    referrer_id    uuid NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    code           text NOT NULL,
    status         text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'REWARDED')),
    source         text NOT NULL DEFAULT 'CODE' CHECK (source IN ('CODE', 'LINK')),
    welcome_coins  int  NOT NULL DEFAULT 0,
    order_id       uuid,
    referrer_coins int  NOT NULL DEFAULT 0,
    referee_coins  int  NOT NULL DEFAULT 0,
    created_at     timestamptz NOT NULL DEFAULT now(),
    rewarded_at    timestamptz,
    CHECK (referee_id <> referrer_id)
);
CREATE INDEX referral_referrer ON referral (referrer_id, rewarded_at);

-- referral coins are their own kind in the coin history
ALTER TABLE coin_ledger DROP CONSTRAINT coin_ledger_kind_check;
ALTER TABLE coin_ledger ADD CONSTRAINT coin_ledger_kind_check CHECK (kind IN ('EARN','REDEEM','REVERSE','EXPIRE','ADJUST','REFERRAL'));
