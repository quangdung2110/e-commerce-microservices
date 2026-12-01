ALTER TABLE "user".user_preferences
    ADD COLUMN revision BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0);

CREATE FUNCTION "user".advance_preferences_revision()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    NEW.revision = OLD.revision + 1;
    NEW.updated_at = clock_timestamp();
    RETURN NEW;
END;
$$;

DROP TRIGGER trg_user_preferences_set_updated_at ON "user".user_preferences;
CREATE TRIGGER trg_user_preferences_set_updated_at
BEFORE UPDATE ON "user".user_preferences
FOR EACH ROW
WHEN (
    OLD.email_enabled IS DISTINCT FROM NEW.email_enabled
    OR OLD.in_app_enabled IS DISTINCT FROM NEW.in_app_enabled
    OR OLD.marketing_enabled IS DISTINCT FROM NEW.marketing_enabled
)
EXECUTE FUNCTION "user".advance_preferences_revision();
