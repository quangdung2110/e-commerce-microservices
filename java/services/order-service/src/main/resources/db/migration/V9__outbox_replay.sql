ALTER TABLE "${flyway:defaultSchema}".outbox_events ADD COLUMN cdc_replay_request_id UUID;

CREATE FUNCTION "${flyway:defaultSchema}".protect_unobserved_outbox() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('order.outbox_replay_event', TRUE) = OLD.event_id::text
       OR EXISTS (
           SELECT 1 FROM "${flyway:defaultSchema}".outbox_delivery_receipts
           WHERE event_id = OLD.event_id AND destination_topic = OLD.destination_topic
       ) THEN
        RETURN OLD;
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_protect_unobserved_outbox
BEFORE DELETE ON "${flyway:defaultSchema}".outbox_events
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".protect_unobserved_outbox();

-- Re-emit the committed row to its original destination without writing a new
-- business event, advancing sequences or touching the notification ledger.
CREATE FUNCTION "${flyway:defaultSchema}".request_outbox_replay(
    p_event_id UUID, p_request_id UUID, p_previous_request_id UUID DEFAULT NULL
) RETURNS TEXT
LANGUAGE plpgsql AS $$
DECLARE
    pending "${flyway:defaultSchema}".outbox_events%ROWTYPE;
    previous_replay_event TEXT;
BEGIN
    IF p_request_id IS NULL THEN
        RAISE EXCEPTION 'recovery request ID is required';
    END IF;

    -- Wait before reading so a concurrent retry sees the replacement row and its request ID.
    PERFORM pg_advisory_xact_lock(hashtextextended('"${flyway:defaultSchema}".outbox_replay:' || p_event_id::text, 0));
    -- The receipt observer takes a key-share lock on this same source row.
    SELECT * INTO pending FROM "${flyway:defaultSchema}".outbox_events
      WHERE event_id = p_event_id FOR UPDATE;
    IF NOT FOUND THEN
        RETURN 'not_found';
    END IF;
    IF EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".outbox_delivery_receipts
        WHERE event_id = p_event_id AND destination_topic = pending.destination_topic
    ) THEN
        RETURN 'already_observed';
    END IF;
    IF pending.cdc_replay_request_id = p_request_id THEN
        RETURN 'already_requested';
    END IF;
    IF pending.cdc_replay_request_id IS DISTINCT FROM p_previous_request_id THEN
        RETURN 'request_changed';
    END IF;

    previous_replay_event := current_setting('order.outbox_replay_event', TRUE);
    PERFORM set_config('order.outbox_replay_event', p_event_id::text, TRUE);
    DELETE FROM "${flyway:defaultSchema}".outbox_events WHERE event_id = p_event_id;
    PERFORM set_config('order.outbox_replay_event', COALESCE(previous_replay_event, ''), TRUE);
    pending.cdc_replay_request_id := p_request_id;
    INSERT INTO "${flyway:defaultSchema}".outbox_events SELECT pending.*;
    RETURN 'requested';
END;
$$;

REVOKE EXECUTE ON FUNCTION "${flyway:defaultSchema}".request_outbox_replay(UUID, UUID, UUID) FROM PUBLIC;
