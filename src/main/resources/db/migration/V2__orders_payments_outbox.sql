-- Milestone 2: checkout, payments, idempotency and the transactional outbox.

ALTER TABLE seats ADD COLUMN price_cents INT NOT NULL DEFAULT 10000;

CREATE TABLE orders (
    id                  BIGSERIAL PRIMARY KEY,
    seat_id             BIGINT      NOT NULL REFERENCES seats (id),
    holder_id           TEXT        NOT NULL,
    amount_cents        INT         NOT NULL,
    status              TEXT        NOT NULL CHECK (status IN
                            ('PENDING_PAYMENT', 'CONFIRMED', 'FAILED', 'REFUND_REQUIRED')),
    provider_charge_id  TEXT,
    failure_reason      TEXT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The database itself refuses a second live order for the same seat. Even if the
-- application had a bug, two people could not both be mid-payment for one seat.
CREATE UNIQUE INDEX orders_one_live_order_per_seat
    ON orders (seat_id) WHERE status IN ('PENDING_PAYMENT', 'CONFIRMED');

-- Reconciliation scans pending orders by age.
CREATE INDEX orders_pending_idx ON orders (created_at) WHERE status = 'PENDING_PAYMENT';

-- One row per (client, Idempotency-Key). A retry with the same key replays the
-- stored response instead of running checkout again.
CREATE TABLE idempotency_keys (
    holder_id        TEXT        NOT NULL,
    idempotency_key  TEXT        NOT NULL,
    request_hash     TEXT        NOT NULL,
    status           TEXT        NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    response_status  INT,
    response_body    JSONB,
    -- If a server crashes mid-request, the key unlocks after this so a retry can recover.
    locked_until     TIMESTAMPTZ NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (holder_id, idempotency_key)
);

-- Transactional outbox: events are written in the SAME transaction as the state
-- change that caused them, then published by a separate relay. No event is lost
-- if the app crashes after committing, and none is sent for a rolled-back change.
CREATE TABLE outbox_events (
    id               BIGSERIAL PRIMARY KEY,
    aggregate_type   TEXT        NOT NULL,
    aggregate_id     TEXT        NOT NULL,
    event_type       TEXT        NOT NULL,
    payload          JSONB       NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at     TIMESTAMPTZ,
    attempts         INT         NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error       TEXT
);

CREATE INDEX outbox_unpublished_idx ON outbox_events (next_attempt_at, id) WHERE published_at IS NULL;

-- Payment providers deliver webhooks at least once. Remembering each event id makes
-- handling them idempotent: a duplicate is recognised and ignored.
CREATE TABLE processed_webhooks (
    provider_event_id  TEXT        PRIMARY KEY,
    event_type         TEXT        NOT NULL,
    received_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Storage for the MOCK payment provider (it stands in for Stripe's own database).
-- The application never reads this table directly; it only talks to the provider over HTTP.
CREATE TABLE mock_provider_charges (
    id               TEXT        PRIMARY KEY,
    idempotency_key  TEXT        NOT NULL UNIQUE,
    order_id         BIGINT      NOT NULL,
    amount_cents     INT         NOT NULL,
    status           TEXT        NOT NULL CHECK (status IN ('SUCCEEDED', 'DECLINED')),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
