-- Tomato Live schema. Owned by platform-engineer; other agents request changes in HANDOFF.md.
-- Idempotent: every statement uses IF NOT EXISTS, so it can be applied on top of an existing
-- schema when DB_RESET_ON_START=false. With reset on, DbResetRunner drops the public schema first.
-- Enum-like columns are text with CHECK constraints using the exact words from CONTEXT.md §3.
-- Identity convention: riders.id = riders.user_id = users.id and restaurants.id = restaurants.user_id
-- = users.id for actors created by the app, so the JWT sub equals the rider / restaurant id.

CREATE TABLE IF NOT EXISTS users (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    role          text NOT NULL,
    name          text NOT NULL,
    email         text,
    password_hash text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT users_role_chk CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN'))
);
CREATE UNIQUE INDEX IF NOT EXISTS users_email_uq ON users (lower(email)) WHERE email IS NOT NULL;

CREATE TABLE IF NOT EXISTS restaurants (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id      uuid NOT NULL UNIQUE REFERENCES users (id),
    name         text NOT NULL,
    lat          double precision NOT NULL,
    lng          double precision NOT NULL,
    prep_minutes int NOT NULL DEFAULT 15,
    created_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT restaurants_lat_chk CHECK (lat BETWEEN -90 AND 90),
    CONSTRAINT restaurants_lng_chk CHECK (lng BETWEEN -180 AND 180),
    CONSTRAINT restaurants_prep_chk CHECK (prep_minutes > 0)
);

CREATE TABLE IF NOT EXISTS riders (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id        uuid NOT NULL UNIQUE REFERENCES users (id),
    capacity       int NOT NULL DEFAULT 2,
    active_load    int NOT NULL DEFAULT 0,
    pending_offers int NOT NULL DEFAULT 0,
    online         boolean NOT NULL DEFAULT false,
    last_seen_at   timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT riders_capacity_positive_chk CHECK (capacity > 0),
    -- Core invariant (CONTEXT.md §4): a rider can never be over-committed.
    CONSTRAINT riders_capacity_chk CHECK (active_load >= 0 AND pending_offers >= 0
                                          AND active_load + pending_offers <= capacity)
);
CREATE INDEX IF NOT EXISTS riders_online_idx ON riders (online);

CREATE TABLE IF NOT EXISTS orders (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id      uuid NOT NULL REFERENCES users (id),
    restaurant_id    uuid NOT NULL REFERENCES restaurants (id),
    rider_id         uuid REFERENCES riders (id),
    status           text NOT NULL DEFAULT 'PLACED',
    payment_status   text NOT NULL DEFAULT 'PENDING',
    items            jsonb NOT NULL DEFAULT '[]'::jsonb,
    subtotal         numeric(10, 2) NOT NULL DEFAULT 0,
    delivery_fee     numeric(10, 2) NOT NULL DEFAULT 0,
    surge_multiplier numeric(4, 2) NOT NULL DEFAULT 1.00,
    total            numeric(10, 2) NOT NULL,
    dropoff_lat      double precision NOT NULL,
    dropoff_lng      double precision NOT NULL,
    dropoff_address  text,  -- optional free text from the order body (step 2)
    idempotency_key  text NOT NULL,
    request_hash     text NOT NULL,
    dispatch_attempt int NOT NULL DEFAULT 0,
    cancel_reason    text,
    promised_at      timestamptz,
    ready_at         timestamptz,  -- step 5: "READY since", set by the ACCEPTED -> READY transition (DB clock)
    assigned_at      timestamptz,
    eta_breached_at  timestamptz,  -- step 6: set once, when an unfinished order passed promised_at (ETA_BREACHED)
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT orders_status_chk CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT orders_payment_status_chk CHECK (payment_status IN ('PENDING', 'PAID', 'FAILED')),
    CONSTRAINT orders_amounts_chk CHECK (subtotal >= 0 AND delivery_fee >= 0 AND total >= 0 AND surge_multiplier > 0),
    CONSTRAINT orders_dispatch_attempt_chk CHECK (dispatch_attempt >= 0),
    CONSTRAINT orders_dropoff_chk CHECK (dropoff_lat BETWEEN -90 AND 90 AND dropoff_lng BETWEEN -180 AND 180),
    -- Idempotent create (CONTEXT.md §4).
    CONSTRAINT orders_customer_idempotency_uq UNIQUE (customer_id, idempotency_key)
);
CREATE INDEX IF NOT EXISTS orders_customer_idx ON orders (customer_id, created_at DESC);
CREATE INDEX IF NOT EXISTS orders_restaurant_idx ON orders (restaurant_id, created_at DESC);
CREATE INDEX IF NOT EXISTS orders_status_idx ON orders (status);
CREATE INDEX IF NOT EXISTS orders_rider_idx ON orders (rider_id) WHERE rider_id IS NOT NULL;
-- Step 5: also added to a schema created before it (DB_RESET_ON_START=false keeps existing tables).
ALTER TABLE orders ADD COLUMN IF NOT EXISTS ready_at timestamptz;
-- Step 5 dispatch reconciler (outbox): READY orders still waiting for a rider, oldest dispatch activity first.
CREATE INDEX IF NOT EXISTS orders_dispatch_backlog_idx ON orders (updated_at) WHERE status = 'READY' AND rider_id IS NULL;
-- Step 6 ETA breach check: unfinished orders not yet marked, earliest promise first.
ALTER TABLE orders ADD COLUMN IF NOT EXISTS eta_breached_at timestamptz;
CREATE INDEX IF NOT EXISTS orders_eta_watch_idx ON orders (promised_at)
    WHERE eta_breached_at IS NULL AND status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP');

-- Step 7 batching: the order the rider already carried when this one was assigned to the same trip.
ALTER TABLE orders ADD COLUMN IF NOT EXISTS batch_with_order_id uuid REFERENCES orders (id);

-- The order "logs" read by AI support. seq gives a deterministic order for events written in the
-- same transaction (at = clock_timestamp() also differs within a transaction).
CREATE TABLE IF NOT EXISTS order_events (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    seq         bigint GENERATED ALWAYS AS IDENTITY,
    order_id    uuid NOT NULL REFERENCES orders (id),
    type        text NOT NULL,
    from_status text,
    to_status   text,
    actor_id    uuid,
    actor_role  text,
    payload     jsonb NOT NULL DEFAULT '{}'::jsonb,
    at          timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT order_events_from_status_chk CHECK (from_status IS NULL OR from_status IN
        ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT order_events_to_status_chk CHECK (to_status IS NULL OR to_status IN
        ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT order_events_actor_role_chk CHECK (actor_role IS NULL OR actor_role IN
        ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN'))
);
CREATE INDEX IF NOT EXISTS order_events_order_idx ON order_events (order_id, at, seq);
CREATE INDEX IF NOT EXISTS order_events_type_idx ON order_events (type, at);

CREATE TABLE IF NOT EXISTS offers (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id     uuid NOT NULL REFERENCES orders (id),
    rider_id     uuid NOT NULL REFERENCES riders (id),
    status       text NOT NULL DEFAULT 'PENDING',
    distance_m   int,
    batched      boolean NOT NULL DEFAULT false,
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz NOT NULL,
    responded_at timestamptz,
    CONSTRAINT offers_status_chk CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'EXPIRED', 'CANCELLED')),
    CONSTRAINT offers_distance_chk CHECK (distance_m IS NULL OR distance_m >= 0)
);
-- Step 7 batching: set (with batched = true) when the offer adds to a trip the rider already carries.
ALTER TABLE offers ADD COLUMN IF NOT EXISTS batch_with_order_id uuid REFERENCES orders (id);
-- At most one live offer and at most one accepted offer per order (CONTEXT.md §4).
CREATE UNIQUE INDEX IF NOT EXISTS offers_one_pending_per_order_uq ON offers (order_id) WHERE status = 'PENDING';
CREATE UNIQUE INDEX IF NOT EXISTS offers_one_accepted_per_order_uq ON offers (order_id) WHERE status = 'ACCEPTED';
CREATE INDEX IF NOT EXISTS offers_status_expires_idx ON offers (status, expires_at);
CREATE INDEX IF NOT EXISTS offers_rider_status_idx ON offers (rider_id, status);
CREATE INDEX IF NOT EXISTS offers_order_idx ON offers (order_id, created_at);

-- Webhook dedupe: one row per provider event id. order_id has no FK so rejected events for
-- unknown orders can still be recorded.
CREATE TABLE IF NOT EXISTS payment_events (
    event_id     text PRIMARY KEY,
    order_id     uuid,
    type         text NOT NULL,
    amount       numeric(10, 2),
    signature_ts bigint,
    outcome      text NOT NULL,
    received_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS payment_events_order_idx ON payment_events (order_id);
