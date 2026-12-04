-- Keep old Review writers compatible during a rolling deployment. Their edit
-- and the corresponding outbox insert commit in the same transaction.
CREATE FUNCTION review.set_review_updated_at() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.content_edited_at IS NULL AND NEW.content_edited_at IS NOT NULL THEN
        IF (to_jsonb(NEW) - 'content_edited_at') = (to_jsonb(OLD) - 'content_edited_at') THEN
            RETURN NEW;
        END IF;
    END IF;
    NEW.updated_at = now();
    RETURN NEW;
END
$$;

CREATE OR REPLACE TRIGGER trg_review_updated_at
    BEFORE UPDATE ON review.reviews
    FOR EACH ROW EXECUTE FUNCTION review.set_review_updated_at();

CREATE FUNCTION review.capture_content_edit_time() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF pg_input_is_valid(NEW.aggregate_id, 'uuid') THEN
        UPDATE review.reviews
           SET content_edited_at = NEW.created_at
         WHERE id = NEW.aggregate_id::uuid AND edit_count = 1
           AND content_edited_at IS NULL;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER trg_capture_content_edit_time
    AFTER INSERT ON review.review_outbox FOR EACH ROW
    WHEN (NEW.aggregate_type = 'REVIEW' AND NEW.event_type = 'com.ecommerce.review.updated.v1')
    EXECUTE FUNCTION review.capture_content_edit_time();

CREATE TABLE review.content_edit_backfill_progress (
    singleton boolean PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    phase text NOT NULL DEFAULT 'collect' CHECK (phase IN ('collect', 'repair', 'done')),
    end_event_id uuid,
    end_event_time timestamptz,
    last_event_id uuid,
    last_event_time timestamptz,
    last_review_id uuid,
    repaired bigint NOT NULL DEFAULT 0,
    unresolved bigint NOT NULL DEFAULT 0,
    conflicts bigint NOT NULL DEFAULT 0
);
INSERT INTO review.content_edit_backfill_progress DEFAULT VALUES;

-- Temporary evidence is cleared in the transaction that records successful verification.
CREATE TABLE review.content_edit_backfill_evidence (
    review_id uuid PRIMARY KEY,
    first_edit timestamptz NOT NULL,
    last_edit timestamptz NOT NULL
);

CREATE FUNCTION review.backfill_content_edits(batch_size integer)
RETURNS review.content_edit_backfill_progress
LANGUAGE plpgsql AS $$
DECLARE
    progress review.content_edit_backfill_progress;
    zero_id constant uuid := '00000000-0000-0000-0000-000000000000';
    next_event_id uuid;
    next_event_time timestamptz;
    next_review_id uuid;
    repaired_count bigint;
    unresolved_count bigint;
    conflict_count bigint;
BEGIN
    IF batch_size IS NULL OR batch_size < 1 OR batch_size > 5000 THEN
        RAISE EXCEPTION 'Invalid Review edit backfill batch size' USING ERRCODE = '22023';
    END IF;

    SELECT * INTO STRICT progress FROM review.content_edit_backfill_progress FOR UPDATE;
    IF progress.phase = 'done' THEN
        RETURN progress;
    END IF;

    IF progress.phase = 'collect' THEN
        IF progress.end_event_id IS NULL THEN
            SELECT event_id, created_at INTO progress.end_event_id, progress.end_event_time
              FROM review.review_outbox ORDER BY event_id DESC, created_at DESC LIMIT 1;
        END IF;

        -- Outbox rows are partitioned, and the primary keys can supply this ordering.
        -- Collect evidence across batches before repairing any review. Distinct edit
        -- times for the same review remain ambiguous even across partition boundaries.
        WITH batch AS MATERIALIZED (
            SELECT event_id, created_at, aggregate_type, event_type, aggregate_id
              FROM review.review_outbox
             WHERE (event_id, created_at) >= (coalesce(progress.last_event_id, zero_id),
                                              coalesce(progress.last_event_time, '-infinity'))
               AND (progress.last_event_id IS NULL
                    OR (event_id, created_at) > (progress.last_event_id, progress.last_event_time))
               AND (event_id, created_at) <= (progress.end_event_id, progress.end_event_time)
             ORDER BY event_id, created_at
             LIMIT batch_size
        ), candidates AS (
            SELECT CASE WHEN pg_input_is_valid(aggregate_id, 'uuid') THEN aggregate_id::uuid END AS review_id,
                   created_at
              FROM batch
             WHERE aggregate_type = 'REVIEW' AND event_type = 'com.ecommerce.review.updated.v1'
        ), collected AS (
            INSERT INTO review.content_edit_backfill_evidence AS evidence (review_id, first_edit, last_edit)
            SELECT review_id, min(created_at), max(created_at)
              FROM candidates WHERE review_id IS NOT NULL GROUP BY review_id
            ON CONFLICT (review_id) DO UPDATE
            SET first_edit = least(evidence.first_edit, excluded.first_edit),
                last_edit = greatest(evidence.last_edit, excluded.last_edit)
        )
        SELECT event_id, created_at INTO next_event_id, next_event_time
          FROM batch ORDER BY event_id DESC, created_at DESC LIMIT 1;

        UPDATE review.content_edit_backfill_progress
           SET end_event_id = progress.end_event_id,
               end_event_time = progress.end_event_time,
               last_event_id = coalesce(next_event_id, progress.last_event_id),
               last_event_time = coalesce(next_event_time, progress.last_event_time),
               phase = CASE WHEN next_event_id IS NULL THEN 'repair' ELSE 'collect' END
         RETURNING * INTO progress;
        RETURN progress;
    END IF;

    SELECT id INTO next_review_id FROM (
        SELECT id FROM review.reviews
         WHERE id >= coalesce(progress.last_review_id, zero_id)
           AND (progress.last_review_id IS NULL OR id > progress.last_review_id)
         ORDER BY id LIMIT batch_size
    ) AS batch ORDER BY id DESC LIMIT 1;

    IF next_review_id IS NULL THEN
        IF progress.conflicts = 0 THEN
            TRUNCATE review.content_edit_backfill_evidence;
        END IF;
        UPDATE review.content_edit_backfill_progress SET phase = 'done' RETURNING * INTO progress;
        RETURN progress;
    END IF;

    UPDATE review.reviews AS r
       SET content_edited_at = e.first_edit
      FROM review.content_edit_backfill_evidence AS e
     WHERE r.id = e.review_id AND e.first_edit = e.last_edit
       AND r.id >= coalesce(progress.last_review_id, zero_id)
       AND (progress.last_review_id IS NULL OR r.id > progress.last_review_id)
       AND r.id <= next_review_id AND r.edit_count = 1 AND r.content_edited_at IS NULL;
    GET DIAGNOSTICS repaired_count = ROW_COUNT;

    -- Verify each completed range after the UPDATE, using the same evidence and
    -- transaction. Missing or ambiguous history has no recoverable timestamp.
    SELECT count(*) FILTER (WHERE r.content_edited_at IS NULL),
           count(*) FILTER (WHERE e.first_edit = e.last_edit AND
                                  r.content_edited_at IS DISTINCT FROM e.first_edit)
      INTO unresolved_count, conflict_count
      FROM review.reviews AS r
      LEFT JOIN review.content_edit_backfill_evidence AS e ON e.review_id = r.id
     WHERE r.id >= coalesce(progress.last_review_id, zero_id)
       AND (progress.last_review_id IS NULL OR r.id > progress.last_review_id)
       AND r.id <= next_review_id AND r.edit_count = 1;

    UPDATE review.content_edit_backfill_progress
       SET last_review_id = next_review_id,
           repaired = progress.repaired + repaired_count,
           unresolved = progress.unresolved + unresolved_count,
           conflicts = progress.conflicts + conflict_count
     RETURNING * INTO progress;
    RETURN progress;
END
$$;
