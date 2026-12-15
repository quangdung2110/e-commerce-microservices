ALTER TABLE public.product_outbox_events ADD COLUMN cdc_replay_request_id UUID;

CREATE TABLE public.outbox_delivery_receipts (
    event_id UUID PRIMARY KEY REFERENCES public.product_outbox_events(event_id) ON DELETE CASCADE,
    kafka_topic TEXT NOT NULL CHECK (kafka_topic IN (
        't.product.events', 't.category.events', 't.catalog.control.events'
    )),
    kafka_partition INTEGER NOT NULL CHECK (kafka_partition >= 0),
    kafka_offset BIGINT NOT NULL CHECK (kafka_offset >= 0),
    observed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE FUNCTION public.protect_unobserved_outbox() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('product.outbox_replay_event', TRUE) = OLD.event_id::text
       OR EXISTS (SELECT 1 FROM public.outbox_delivery_receipts WHERE event_id = OLD.event_id) THEN
        RETURN OLD;
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_protect_unobserved_outbox
BEFORE DELETE ON public.product_outbox_events
FOR EACH ROW EXECUTE FUNCTION public.protect_unobserved_outbox();

-- Re-emit the existing fact as an INSERT in a single transaction. The original age and
-- aggregate revision remain intact, and a retried request cannot publish a new copy.
CREATE FUNCTION public.request_outbox_replay(
    p_event_id UUID, p_request_id UUID, p_previous_request_id UUID DEFAULT NULL
) RETURNS TEXT
LANGUAGE plpgsql AS $$
DECLARE
    pending public.product_outbox_events%ROWTYPE;
    previous_replay_event TEXT;
BEGIN
    IF p_request_id IS NULL THEN
        RAISE EXCEPTION 'recovery request ID is required';
    END IF;

    -- Wait before reading so a concurrent retry sees the replacement row and its request ID.
    PERFORM pg_advisory_xact_lock(hashtextextended('product.outbox_replay:' || p_event_id::text, 0));
    SELECT * INTO pending FROM public.product_outbox_events
      WHERE event_id = p_event_id FOR UPDATE;
    IF NOT FOUND THEN
        RETURN 'not_found';
    END IF;
    IF EXISTS (SELECT 1 FROM public.outbox_delivery_receipts WHERE event_id = p_event_id) THEN
        RETURN 'already_observed';
    END IF;
    IF pending.cdc_replay_request_id = p_request_id THEN
        RETURN 'already_requested';
    END IF;
    IF pending.cdc_replay_request_id IS DISTINCT FROM p_previous_request_id THEN
        RETURN 'request_changed';
    END IF;

    previous_replay_event := current_setting('product.outbox_replay_event', TRUE);
    PERFORM set_config('product.outbox_replay_event', p_event_id::text, TRUE);
    DELETE FROM public.product_outbox_events WHERE event_id = p_event_id;
    PERFORM set_config('product.outbox_replay_event', COALESCE(previous_replay_event, ''), TRUE);
    pending.cdc_replay_request_id := p_request_id;
    INSERT INTO public.product_outbox_events SELECT pending.*;
    RETURN 'requested';
END;
$$;

REVOKE EXECUTE ON FUNCTION public.request_outbox_replay(UUID, UUID, UUID) FROM PUBLIC;
