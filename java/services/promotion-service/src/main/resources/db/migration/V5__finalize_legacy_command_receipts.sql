-- V2 protected new cancellations but also rejected UPDATEs to historical receipts.
-- Check proof at creation and when the operation or proof values change. Redis
-- finalization and retention may continue to maintain receipts created before V2.
ALTER TABLE promotion_command_receipts DROP CONSTRAINT chk_receipts_migration_proof;

CREATE FUNCTION check_receipt_migration_proof() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF (NEW.operation_type, NEW.migration_record_id, NEW.pre_watermark_evidence_sha256)
           IS NOT DISTINCT FROM
           (OLD.operation_type, OLD.migration_record_id, OLD.pre_watermark_evidence_sha256) THEN
            RETURN NEW;
        END IF;
    END IF;

    IF (NEW.operation_type = 'CANCEL_CONFIRMED'
            AND NEW.migration_record_id IS NOT NULL AND NEW.pre_watermark_evidence_sha256 IS NOT NULL)
        OR (NEW.operation_type = 'CONFIRM'
            AND NEW.migration_record_id IS NULL AND NEW.pre_watermark_evidence_sha256 IS NULL) THEN
        RETURN NEW;
    END IF;

    RAISE EXCEPTION 'Invalid migration proof for promotion receipt'
        USING ERRCODE = '23514', CONSTRAINT = 'chk_receipts_migration_proof';
END
$$;

CREATE TRIGGER trg_check_receipt_migration_proof
    BEFORE INSERT OR UPDATE OF operation_type, migration_record_id, pre_watermark_evidence_sha256
    ON promotion_command_receipts
    FOR EACH ROW EXECUTE FUNCTION check_receipt_migration_proof();
