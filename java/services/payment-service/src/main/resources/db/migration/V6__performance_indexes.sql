-- Wave 3 performance indexes for payment initiation, webhook retention, and expiration sweeper.
CREATE INDEX IF NOT EXISTS idx_provider_operations_command_idempotency_key
    ON provider_operations (command_idempotency_key)
    WHERE command_idempotency_key IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_webhook_logs_received_at
    ON webhook_logs (received_at);

CREATE INDEX IF NOT EXISTS idx_payment_transactions_client_expires_at
    ON payment_transactions (client_expires_at)
    WHERE client_expires_at IS NOT NULL;
