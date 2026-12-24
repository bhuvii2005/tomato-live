-- ============================================================================
-- Tomato Live — Initial PostgreSQL Schema (V1)
-- Enforces critical domain invariants directly at the database layer:
--   1. Zero rider capacity overflow (CHECK active_orders_count <= capacity)
--   2. At most ONE pending offer per order (partial unique index)
--   3. Zero double assignment EVER (partial unique index on status='ACCEPTED')
--   4. Idempotent order creation per (customer_id, idempotency_key)
--   5. Idempotent payment webhook processing via payment_events PK
-- ============================================================================

CREATE TABLE users (
    id              UUID PRIMARY KEY,
    email           VARCHAR(255) NOT NULL UNIQUE,
    password_hash   VARCHAR(255) NOT NULL,
    name            VARCHAR(255) NOT NULL,
    role            VARCHAR(32)  NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE restaurants (
    id               UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    name             VARCHAR(255)     NOT NULL,
    lat              DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lng              DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
    avg_prep_minutes INT              NOT NULL DEFAULT 15 CHECK (avg_prep_minutes > 0),
    created_at       TIMESTAMPTZ      NOT NULL DEFAULT NOW()
);

CREATE TABLE riders (
    id                  UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    name                VARCHAR(255) NOT NULL,
    capacity            INT          NOT NULL DEFAULT 2 CHECK (capacity >= 1),
    active_orders_count INT          NOT NULL DEFAULT 0,
    is_online           BOOLEAN      NOT NULL DEFAULT FALSE,
    last_seen_at        TIMESTAMPTZ  NULL,
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_rider_capacity CHECK (active_orders_count >= 0 AND active_orders_count <= capacity)
);

CREATE TABLE orders (
    id                UUID PRIMARY KEY,
    customer_id       UUID             NOT NULL REFERENCES users(id),
    restaurant_id     UUID             NOT NULL REFERENCES restaurants(id),
    rider_id          UUID             NULL REFERENCES riders(id),
    status            VARCHAR(32)      NOT NULL CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    payment_status    VARCHAR(32)      NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING', 'PAID', 'FAILED', 'REFUNDED')),
    items_json        TEXT             NOT NULL DEFAULT '[]',
    total             NUMERIC(12, 2)   NOT NULL CHECK (total >= 0),
    surge_multiplier  NUMERIC(4, 2)    NOT NULL DEFAULT 1.00,
    pickup_lat        DOUBLE PRECISION NOT NULL,
    pickup_lng        DOUBLE PRECISION NOT NULL,
    dropoff_lat       DOUBLE PRECISION NOT NULL,
    dropoff_lng       DOUBLE PRECISION NOT NULL,
    batch_group_id    UUID             NULL,
    idempotency_key   VARCHAR(255)     NULL,
    idempotency_hash  VARCHAR(64)      NULL,
    placed_at         TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    accepted_at       TIMESTAMPTZ      NULL,
    ready_at          TIMESTAMPTZ      NULL,
    assigned_at       TIMESTAMPTZ      NULL,
    picked_up_at      TIMESTAMPTZ      NULL,
    delivered_at      TIMESTAMPTZ      NULL,
    cancelled_at      TIMESTAMPTZ      NULL,
    updated_at        TIMESTAMPTZ      NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX uq_orders_customer_idempotency
    ON orders (customer_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX idx_orders_status ON orders (status);
CREATE INDEX idx_orders_customer_placed ON orders (customer_id, placed_at DESC);
CREATE INDEX idx_orders_rider_status ON orders (rider_id, status) WHERE rider_id IS NOT NULL;
CREATE INDEX idx_orders_ready_unassigned ON orders (ready_at ASC) WHERE status = 'READY' AND rider_id IS NULL;

CREATE TABLE order_status_history (
    id           BIGSERIAL   PRIMARY KEY,
    order_id     UUID        NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    from_status  VARCHAR(32) NULL,
    to_status    VARCHAR(32) NOT NULL,
    changed_by   UUID        NULL,
    reason       TEXT        NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_order_history_order ON order_status_history (order_id, created_at ASC);

CREATE TABLE dispatch_offers (
    id              UUID PRIMARY KEY,
    order_id        UUID             NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id        UUID             NOT NULL REFERENCES riders(id) ON DELETE CASCADE,
    status          VARCHAR(32)      NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'EXPIRED', 'SUPERSEDED')),
    attempt_number  INT              NOT NULL DEFAULT 1,
    distance_km     DOUBLE PRECISION NULL,
    is_batched      BOOLEAN          NOT NULL DEFAULT FALSE,
    expires_at      TIMESTAMPTZ      NOT NULL,
    created_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    responded_at    TIMESTAMPTZ      NULL
);

-- HARD INVARIANT #1: Only ONE pending offer may exist for an order at any instant.
CREATE UNIQUE INDEX uq_offers_one_pending_per_order
    ON dispatch_offers (order_id)
    WHERE status = 'PENDING';

-- HARD INVARIANT #2: Only ONE accepted offer may EVER exist for an order (zero double assignment).
CREATE UNIQUE INDEX uq_offers_one_accepted_per_order
    ON dispatch_offers (order_id)
    WHERE status = 'ACCEPTED';

CREATE INDEX idx_offers_rider_pending ON dispatch_offers (rider_id, expires_at) WHERE status = 'PENDING';
CREATE INDEX idx_offers_order_rider ON dispatch_offers (order_id, rider_id);
CREATE INDEX idx_offers_pending_expiry ON dispatch_offers (expires_at) WHERE status = 'PENDING';

CREATE TABLE payment_events (
    event_id      VARCHAR(255)   PRIMARY KEY,
    order_id      UUID           NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    event_type    VARCHAR(64)    NOT NULL,
    amount        NUMERIC(12, 2) NULL,
    raw_payload   TEXT           NOT NULL,
    processed_at  TIMESTAMPTZ    NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_payment_events_order ON payment_events (order_id);

CREATE TABLE support_interactions (
    id                 UUID         PRIMARY KEY,
    order_id           UUID         NULL REFERENCES orders(id) ON DELETE SET NULL,
    user_id            UUID         NOT NULL REFERENCES users(id),
    question           TEXT         NOT NULL,
    answer             TEXT         NOT NULL,
    verified_status    VARCHAR(32)  NULL,
    delay_reason_code  VARCHAR(64)  NOT NULL,
    delay_confidence   DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    evidence_json      TEXT         NOT NULL DEFAULT '[]',
    tools_called_json  TEXT         NOT NULL DEFAULT '[]',
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_support_delay_reason ON support_interactions (delay_reason_code, created_at DESC);
