-- Tune hot queue/staging tables against dead-tuple bloat and autovacuum WAL spikes.
-- outbox_event is now a pure staging table drained by DELETE ... RETURNING in ExportSequencer.

ALTER TABLE outbox_event DROP CONSTRAINT IF EXISTS outbox_event_sequence_key;

ALTER TABLE outbox_event SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_vacuum_threshold = 200,
    autovacuum_analyze_scale_factor = 0.05
);

ALTER TABLE sku_availability_dirty SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_vacuum_threshold = 200,
    autovacuum_analyze_scale_factor = 0.05
);

ALTER TABLE readiness_publication_task SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_vacuum_threshold = 200,
    autovacuum_analyze_scale_factor = 0.05
);

ALTER TABLE worker_lease SET (
    fillfactor = 50,
    autovacuum_vacuum_scale_factor = 0.0,
    autovacuum_vacuum_threshold = 50
);

-- Covering partial index matches ORDER BY created_at, sku_id, catalog_revision without tie-sort.
CREATE INDEX idx_readiness_publication_task_claimable
    ON readiness_publication_task (created_at, sku_id, catalog_revision)
    WHERE completed_at IS NULL;

DROP INDEX IF EXISTS idx_readiness_publication_task_open;
