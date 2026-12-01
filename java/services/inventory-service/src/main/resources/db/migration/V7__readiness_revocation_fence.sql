ALTER TABLE search_projection_readiness
    ALTER COLUMN registered_at DROP NOT NULL,
    ADD CONSTRAINT chk_readiness_registered_or_revoked
        CHECK (registered_at IS NOT NULL OR revoked_at IS NOT NULL);
