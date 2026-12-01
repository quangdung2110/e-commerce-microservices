ALTER TABLE user_preference
    ADD COLUMN source_revision bigint NOT NULL DEFAULT 0 CHECK (source_revision >= 0),
    ADD COLUMN marketing_complaint_version bigint NOT NULL DEFAULT 0 CHECK (marketing_complaint_version >= 0);

-- A legacy opt-out and a locally applied spam complaint shared the same state.
-- Preserve the ordering fence for those rows until a newer source update.
UPDATE user_preference
SET marketing_complaint_version = GREATEST(version, 0)
WHERE NOT marketing_enabled;
