-- Decouple outbox claiming from Kafka network I/O (Step 7):
-- Poller claims a batch with a bounded lease in a short transaction, publishes
-- outside any DB transaction, and confirms published rows / releases failed
-- rows in a second short transaction. Columns are nullable and additive so
-- Debezium Outbox Event Router (notification_outbox_publication) is unaffected.
ALTER TABLE outbox
    ADD COLUMN IF NOT EXISTS claimed_by    text,
    ADD COLUMN IF NOT EXISTS claimed_until timestamptz;

CREATE INDEX IF NOT EXISTS idx_outbox_unpublished_agg_claimed
    ON outbox (aggregateid)
    WHERE published_at IS NULL AND claimed_until IS NOT NULL;
