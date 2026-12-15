ALTER TABLE review.review_outbox ADD COLUMN cdc_replay_request_id UUID;

CREATE TABLE review.outbox_delivery_receipts (
    event_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    kafka_topic TEXT NOT NULL CHECK (kafka_topic = 't.review.events'),
    kafka_partition INTEGER NOT NULL CHECK (kafka_partition >= 0),
    kafka_offset BIGINT NOT NULL CHECK (kafka_offset >= 0),
    observed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (event_id, created_at),
    FOREIGN KEY (event_id, created_at) REFERENCES review.review_outbox(event_id, created_at) ON DELETE CASCADE
);

CREATE FUNCTION review.protect_unobserved_outbox() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('review.outbox_replay_event', TRUE) = OLD.event_id::text
       OR EXISTS (SELECT 1 FROM review.outbox_delivery_receipts
                  WHERE event_id = OLD.event_id AND created_at = OLD.created_at) THEN
        RETURN OLD;
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_protect_unobserved_outbox
BEFORE DELETE ON review.review_outbox
FOR EACH ROW EXECUTE FUNCTION review.protect_unobserved_outbox();

CREATE FUNCTION review.request_outbox_replay(
    p_event_id UUID, p_created_at TIMESTAMPTZ, p_request_id UUID, p_previous_request_id UUID DEFAULT NULL
) RETURNS TEXT
LANGUAGE plpgsql AS $$
DECLARE
    pending review.review_outbox%ROWTYPE;
    previous_replay_event TEXT;
BEGIN
    IF p_created_at IS NULL OR p_request_id IS NULL THEN
        RAISE EXCEPTION 'source timestamp and recovery request ID are required';
    END IF;

    -- Wait before reading so a concurrent retry sees the replacement row and its request ID.
    PERFORM pg_advisory_xact_lock(hashtextextended('review.outbox_replay:' || p_event_id::text, 0));
    SELECT * INTO pending FROM review.review_outbox
      WHERE event_id = p_event_id AND created_at = p_created_at FOR UPDATE;
    IF NOT FOUND THEN
        RETURN 'not_found';
    END IF;
    IF EXISTS (SELECT 1 FROM review.outbox_delivery_receipts
               WHERE event_id = p_event_id AND created_at = p_created_at) THEN
        RETURN 'already_observed';
    END IF;
    IF pending.cdc_replay_request_id = p_request_id THEN
        RETURN 'already_requested';
    END IF;
    IF pending.cdc_replay_request_id IS DISTINCT FROM p_previous_request_id THEN
        RETURN 'request_changed';
    END IF;

    previous_replay_event := current_setting('review.outbox_replay_event', TRUE);
    PERFORM set_config('review.outbox_replay_event', p_event_id::text, TRUE);
    DELETE FROM review.review_outbox WHERE event_id = p_event_id AND created_at = p_created_at;
    PERFORM set_config('review.outbox_replay_event', COALESCE(previous_replay_event, ''), TRUE);
    pending.cdc_replay_request_id := p_request_id;
    INSERT INTO review.review_outbox SELECT pending.*;
    RETURN 'requested';
END;
$$;

-- Partition DDL bypasses row triggers. Check the closed month and remove its rows and
-- receipts together under the same lock, including against direct writes to the child.
CREATE FUNCTION review.drop_verified_outbox_partition(p_month DATE) RETURNS TEXT
LANGUAGE plpgsql AS $$
DECLARE
    upper_bound TIMESTAMPTZ;
    relation_name TEXT;
    has_unobserved BOOLEAN;
    has_rows_in_open_month BOOLEAN;
BEGIN
    IF p_month IS NULL OR EXTRACT(DAY FROM p_month) <> 1 THEN
        RAISE EXCEPTION 'partition month must be the first day of a UTC month';
    END IF;
    upper_bound := (p_month + INTERVAL '1 month') AT TIME ZONE 'UTC';
    IF upper_bound > CURRENT_TIMESTAMP THEN
        RETURN 'month_open';
    END IF;
    relation_name := 'review_outbox_y' || to_char(p_month, 'YYYY"m"MM');

    LOCK TABLE ONLY review.review_outbox IN ACCESS EXCLUSIVE MODE;
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_inherits
                   WHERE inhparent = 'review.review_outbox'::regclass
                     AND inhrelid = to_regclass(format('review.%I', relation_name))) THEN
        RETURN 'not_found';
    END IF;
    EXECUTE format('LOCK TABLE review.%I IN ACCESS EXCLUSIVE MODE', relation_name);
    -- Older partitions could have been defined using the session time zone.
    EXECUTE format('SELECT EXISTS (SELECT 1 FROM review.%I WHERE created_at >= $1)', relation_name)
        INTO has_rows_in_open_month USING date_trunc('month', CURRENT_TIMESTAMP, 'UTC');
    IF has_rows_in_open_month THEN
        RETURN 'month_open';
    END IF;
    EXECUTE format(
        'SELECT EXISTS (SELECT 1 FROM review.%I o WHERE NOT EXISTS (
             SELECT 1 FROM review.outbox_delivery_receipts r
             WHERE r.event_id = o.event_id AND r.created_at = o.created_at))', relation_name
    ) INTO has_unobserved;
    IF has_unobserved THEN
        RETURN 'unobserved_events';
    END IF;

    EXECUTE format(
        'DELETE FROM review.outbox_delivery_receipts r USING review.%I o
         WHERE r.event_id = o.event_id AND r.created_at = o.created_at', relation_name
    );
    EXECUTE format('ALTER TABLE review.review_outbox DETACH PARTITION review.%I', relation_name);
    EXECUTE format('DROP TABLE review.%I', relation_name);
    RETURN 'dropped';
END;
$$;

REVOKE EXECUTE ON FUNCTION review.request_outbox_replay(UUID, TIMESTAMPTZ, UUID, UUID) FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION review.drop_verified_outbox_partition(DATE) FROM PUBLIC;
