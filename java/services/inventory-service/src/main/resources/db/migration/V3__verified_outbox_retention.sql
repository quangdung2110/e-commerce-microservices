-- An attached replication connection is not delivery proof. Only the recovery verifier
-- may advance this prefix after checking every retained event against Kafka.
ALTER TABLE export_retention
    ADD COLUMN kafka_verified_sequence BIGINT NOT NULL DEFAULT 0
        CHECK (kafka_verified_sequence >= 0);

-- Already purged history cannot be verified retroactively. Protect every remaining row.
UPDATE export_retention SET kafka_verified_sequence = retention_floor;
