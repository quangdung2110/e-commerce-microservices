DROP INDEX IF EXISTS idx_outbox_unpublished_agg_claimed;

ALTER TABLE outbox
    DROP COLUMN IF EXISTS claimed_until,
    DROP COLUMN IF EXISTS claimed_by;
