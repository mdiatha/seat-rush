-- Milestone 1: events and their seat inventory.
-- Postgres is the single source of truth for who holds which seat.

CREATE TABLE events (
    id          BIGSERIAL PRIMARY KEY,
    name        TEXT        NOT NULL,
    starts_at   TIMESTAMPTZ NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE seats (
    id               BIGSERIAL PRIMARY KEY,
    event_id         BIGINT      NOT NULL REFERENCES events (id) ON DELETE CASCADE,
    section          TEXT        NOT NULL,
    row_label        TEXT        NOT NULL,
    seat_number      INT         NOT NULL,
    status           TEXT        NOT NULL DEFAULT 'AVAILABLE'
                                 CHECK (status IN ('AVAILABLE', 'HELD', 'SOLD')),
    held_by          TEXT,
    hold_expires_at  TIMESTAMPTZ,
    -- Bumped on every change; used by the optimistic-locking strategy.
    version          BIGINT      NOT NULL DEFAULT 0,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT seats_unique_position UNIQUE (event_id, section, row_label, seat_number),
    -- A HELD seat must always say who holds it and until when.
    CONSTRAINT seats_hold_complete CHECK (
        status <> 'HELD' OR (held_by IS NOT NULL AND hold_expires_at IS NOT NULL)
    )
);

-- Availability counts and listings per event.
CREATE INDEX seats_event_status_idx ON seats (event_id, status);

-- The expiry sweeper only ever looks at held seats, ordered by expiry.
CREATE INDEX seats_hold_expiry_idx ON seats (hold_expires_at) WHERE status = 'HELD';
