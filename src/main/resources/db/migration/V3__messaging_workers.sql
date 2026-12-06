-- Milestone 3: RabbitMQ workers for notifications, receipts and refunds.

-- A REFUND_REQUIRED order becomes REFUNDED once the refund worker has returned the money.
ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check CHECK (status IN
    ('PENDING_PAYMENT', 'CONFIRMED', 'FAILED', 'REFUND_REQUIRED', 'REFUNDED'));

-- Idempotent consumers: RabbitMQ delivers at least once, so every worker records the
-- message ids it has handled. The insert and the worker's side effect share one
-- transaction: if the side effect fails, the record rolls back and the redelivery is processed.
CREATE TABLE processed_messages (
    consumer      TEXT        NOT NULL,
    message_id    TEXT        NOT NULL,
    processed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, message_id)
);

-- Emails the notification worker "sent" (simulated: written here instead of SMTP).
-- The unique constraint is a second line of defence: one email per order per template.
CREATE TABLE sent_emails (
    id          BIGSERIAL PRIMARY KEY,
    order_id    BIGINT      NOT NULL REFERENCES orders (id),
    recipient   TEXT        NOT NULL,
    template    TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT sent_emails_once UNIQUE (order_id, template)
);

CREATE TABLE receipts (
    order_id      BIGINT      PRIMARY KEY REFERENCES orders (id),
    holder_id     TEXT        NOT NULL,
    amount_cents  INT         NOT NULL,
    charge_id     TEXT        NOT NULL,
    issued_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Mock payment provider: refunds, idempotent by key like its charges.
CREATE TABLE mock_provider_refunds (
    id               TEXT        PRIMARY KEY,
    idempotency_key  TEXT        NOT NULL UNIQUE,
    charge_id        TEXT        NOT NULL,
    amount_cents     INT         NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
