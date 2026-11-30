-- A transient wake-up hint only; the orders table remains the durable recovery source.
-- PostgreSQL delivers NOTIFY only if this transaction commits.
CREATE FUNCTION notify_order_status_changed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('order_status_changed', NEW.id::text);
    RETURN NEW;
END;
$$;

CREATE TRIGGER order_status_or_payment_changed
AFTER UPDATE OF status, payment_status ON orders
FOR EACH ROW
WHEN (OLD.status IS DISTINCT FROM NEW.status OR OLD.payment_status IS DISTINCT FROM NEW.payment_status)
EXECUTE FUNCTION notify_order_status_changed();
