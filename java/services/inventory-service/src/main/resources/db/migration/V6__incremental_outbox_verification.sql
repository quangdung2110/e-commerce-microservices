-- Only published_event belongs to the Debezium publication. Verification writes must not be relayed.
INSERT INTO worker_lease (lease_name, holder, fencing_token, expires_at)
VALUES ('outbox-verifier', NULL, 0, 'epoch');

CREATE TABLE outbox_verification_checkpoint (
    topic VARCHAR(128) NOT NULL,
    partition_id INTEGER NOT NULL CHECK (partition_id >= 0),
    topic_id TEXT NOT NULL,
    next_offset BIGINT NOT NULL CHECK (next_offset >= 0),
    bootstrap_offset BIGINT NOT NULL CHECK (bootstrap_offset >= 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (topic, partition_id)
);

-- Temporary evidence beyond the fully verified prefix. Never duplicate the event payload.
CREATE TABLE outbox_verification_evidence (
    sequence BIGINT PRIMARY KEY REFERENCES published_event(sequence) ON DELETE CASCADE,
    event_id UUID NOT NULL UNIQUE,
    verified_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE outbox_verification_status (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    last_success_at TIMESTAMPTZ,
    failure_kind TEXT,
    history_resets BIGINT NOT NULL DEFAULT 0,
    last_history_reset_at TIMESTAMPTZ,
    bootstrap_through_sequence BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
INSERT INTO outbox_verification_status(id) VALUES (1);
