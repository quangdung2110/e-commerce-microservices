-- A technical change lets an otherwise idle database acknowledge cluster-wide WAL.
CREATE TABLE public.debezium_heartbeat (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    updated_at TIMESTAMPTZ NOT NULL
);
INSERT INTO public.debezium_heartbeat VALUES (1, clock_timestamp());
ALTER PUBLICATION review_outbox_publication ADD TABLE public.debezium_heartbeat;
