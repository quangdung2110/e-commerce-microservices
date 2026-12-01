DROP TRIGGER trg_user_preferences_set_updated_at ON "user".user_preferences;
DROP FUNCTION "user".advance_preferences_revision();
ALTER TABLE "user".user_preferences DROP COLUMN revision;

CREATE TRIGGER trg_user_preferences_set_updated_at
BEFORE UPDATE ON "user".user_preferences
FOR EACH ROW
WHEN (
    OLD.email_enabled IS DISTINCT FROM NEW.email_enabled
    OR OLD.in_app_enabled IS DISTINCT FROM NEW.in_app_enabled
    OR OLD.marketing_enabled IS DISTINCT FROM NEW.marketing_enabled
)
EXECUTE FUNCTION "user".set_updated_at();
