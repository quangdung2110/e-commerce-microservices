UPDATE user_preference
SET version = GREATEST(version, marketing_complaint_version)
WHERE marketing_complaint_version > version;

ALTER TABLE user_preference
    DROP COLUMN marketing_complaint_version,
    DROP COLUMN source_revision;
