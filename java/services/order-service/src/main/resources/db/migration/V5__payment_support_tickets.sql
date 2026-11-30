CREATE TABLE payment_support_tickets (
    id                      UUID PRIMARY KEY,
    buyer_id                UUID NOT NULL,
    order_id                BIGINT REFERENCES orders(id),
    order_code              VARCHAR(32),
    payment_transaction_id  VARCHAR(120),
    category                VARCHAR(32) NOT NULL
        CHECK (category IN ('DUPLICATE_CHARGE', 'CHARGED_NO_ORDER', 'REFUND_NOT_RECEIVED', 'OTHER')),
    description             VARCHAR(2000) NOT NULL CHECK (length(description) > 0),
    status                  VARCHAR(16) NOT NULL DEFAULT 'OPEN'
        CHECK (status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED')),
    version                 INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1),
    idempotency_key         VARCHAR(128) NOT NULL,
    request_digest          VARCHAR(71) NOT NULL,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (buyer_id, idempotency_key),
    CHECK ((order_id IS NULL) = (order_code IS NULL)),
    CHECK (order_id IS NOT NULL OR payment_transaction_id IS NULL),
    CHECK (order_id IS NOT NULL OR category = 'CHARGED_NO_ORDER')
);

CREATE INDEX idx_payment_support_buyer_feed ON payment_support_tickets (buyer_id, created_at DESC, id DESC);
CREATE INDEX idx_payment_support_feed ON payment_support_tickets (created_at DESC, id DESC);
CREATE INDEX idx_payment_support_status_feed ON payment_support_tickets (status, created_at DESC, id DESC);
CREATE INDEX idx_payment_support_category_feed ON payment_support_tickets (category, created_at DESC, id DESC);
CREATE INDEX idx_payment_support_order_feed ON payment_support_tickets (order_id, created_at DESC, id DESC);

CREATE TABLE payment_support_updates (
    ticket_id               UUID NOT NULL REFERENCES payment_support_tickets(id),
    version                 INTEGER NOT NULL CHECK (version >= 2),
    actor_id                UUID NOT NULL,
    author                  VARCHAR(5) NOT NULL CHECK (author IN ('BUYER', 'ADMIN')),
    message                 VARCHAR(2000) CHECK (length(message) > 0),
    previous_status         VARCHAR(16) NOT NULL CHECK (previous_status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED')),
    status                  VARCHAR(16) NOT NULL CHECK (status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED')),
    idempotency_key         VARCHAR(128) NOT NULL,
    request_digest          VARCHAR(71) NOT NULL,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (ticket_id, version),
    UNIQUE (ticket_id, author, actor_id, idempotency_key),
    CHECK (message IS NOT NULL OR previous_status <> status),
    CHECK (author <> 'BUYER' OR message IS NOT NULL)
);
