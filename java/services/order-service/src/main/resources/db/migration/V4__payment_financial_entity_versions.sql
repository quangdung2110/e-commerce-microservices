-- The retained inbox is the per-entity ordering ledger, including facts accepted by V3 workers.
CREATE INDEX idx_order_consumed_payment_bound
    ON order_consumed_events (order_id, stream_id, source_revision DESC)
    WHERE source = '/services/payment' AND status IN ('ROUTED', 'APPLIED');

CREATE VIEW order_accepted_payment_facts AS
SELECT e.order_id, e.stream_id AS payment_transaction_id, e.source_revision AS financial_state_version,
       split_part(e.event_type, '.', 4) AS entity_type,
       CASE split_part(e.event_type, '.', 4)
           WHEN 'transaction' THEN e.stream_id
           WHEN 'refund' THEN e.payload #>> '{data,refund_transaction_id}'
           WHEN 'dispute' THEN e.payload #>> '{data,dispute_transaction_id}'
       END AS entity_id
FROM order_consumed_events e
JOIN order_payment_attempts a ON a.order_id = e.order_id AND a.payment_transaction_id = e.stream_id
WHERE e.source = '/services/payment' AND e.status IN ('ROUTED', 'APPLIED')
  AND e.source_revision BETWEEN 1 AND a.last_financial_state_version
  AND CASE split_part(e.event_type, '.', 4)
      WHEN 'transaction' THEN e.payload #>> '{data,payment_attempt_number}' = a.payment_attempt_number::text
                          AND e.payload #>> '{data,amount,amount_minor}' = a.amount_minor::text
                          AND e.payload #>> '{data,amount,currency}' = a.currency
      WHEN 'refund' THEN e.status = 'ROUTED'
      WHEN 'dispute' THEN e.status = 'APPLIED' AND NOT EXISTS (
          SELECT 1 FROM order_reconciliation_obligations o
          JOIN order_reconciliation_evidence v ON v.obligation_id = o.obligation_id
          WHERE o.order_id = e.order_id AND o.resource_id = e.stream_id
            AND o.obligation_type = 'CAPTURE_AFTER_TERMINAL_NON_CAPTURE'
            AND v.source = 'PAYMENT_RECONCILIATION' AND v.reference = 'payment-event/' || e.event_id
      )
      ELSE false
  END;

CREATE INDEX idx_order_consumed_refund_recovery
    ON order_consumed_events (order_id, stream_id, source_revision DESC)
    WHERE source = '/services/payment' AND event_type LIKE 'com.ecommerce.payment.refund.%.v2';

-- Retry only the newest unambiguous terminal fact that a different entity could have suppressed.
-- Leave rejected rows intact until a corrected worker revalidates and routes them transactionally.
CREATE VIEW order_recoverable_refund_facts AS
SELECT e.order_id, e.event_id, e.received_at
FROM order_consumed_events e
JOIN order_refund_cases c ON c.order_id = e.order_id
JOIN orders o ON o.id = c.order_id AND o.captured_payment_transaction_id = e.stream_id
JOIN order_payment_attempts a ON a.order_id = e.order_id AND a.payment_transaction_id = e.stream_id
WHERE e.source = '/services/payment' AND e.status = 'REJECTED' AND e.reject_reason = 'STALE_FINANCIAL_VERSION'
  AND e.event_type IN ('com.ecommerce.payment.refund.succeeded.v2', 'com.ecommerce.payment.refund.failed.v2',
                       'com.ecommerce.payment.refund.reversed.v2')
  AND (c.case_status = 'WAITING_PAYMENT_REFUND_RESULT'
       OR (c.case_status = 'SUCCEEDED' AND e.event_type = 'com.ecommerce.payment.refund.reversed.v2'))
  AND c.refund_command_id IS NOT NULL
  AND e.payload #>> '{data,refund_transaction_id}' = c.refund_transaction_id
  AND e.payload #>> '{data,payment_attempt_number}' = a.payment_attempt_number::text
  AND e.payload #>> '{data,refund_amount,amount_minor}' = c.refund_amount_locked_minor::text
  AND e.payload #>> '{data,refund_amount,currency}' = a.currency
  AND EXISTS (
      SELECT 1 FROM order_accepted_payment_facts f
      WHERE f.order_id = e.order_id AND f.payment_transaction_id = e.stream_id
        AND f.financial_state_version > e.source_revision AND f.entity_type <> 'refund'
  )
  AND NOT EXISTS (
      SELECT 1 FROM order_accepted_payment_facts f
      WHERE f.order_id = e.order_id AND f.payment_transaction_id = e.stream_id
        AND f.financial_state_version = e.source_revision
  )
  AND NOT EXISTS (
      SELECT 1 FROM order_consumed_events active
      WHERE active.source = e.source AND active.stream_id = e.stream_id AND active.event_type = e.event_type
        AND active.source_revision = e.source_revision AND active.status <> 'REJECTED'
  )
  AND NOT EXISTS (
      SELECT 1 FROM order_consumed_events newer
      WHERE newer.order_id = e.order_id AND newer.stream_id = e.stream_id AND newer.source = e.source
        AND newer.event_type LIKE 'com.ecommerce.payment.refund.%.v2'
        AND newer.source_revision >= e.source_revision
        AND newer.payload #>> '{data,refund_transaction_id}' = c.refund_transaction_id
        AND newer.payload #>> '{data,payment_attempt_number}' = a.payment_attempt_number::text
        AND newer.payload #>> '{data,refund_amount,amount_minor}' = c.refund_amount_locked_minor::text
        AND newer.payload #>> '{data,refund_amount,currency}' = a.currency
        AND (newer.status IN ('ROUTED', 'PENDING_IDENTITY_BIND')
             OR (newer.status = 'REJECTED' AND newer.reject_reason IN ('STALE_FINANCIAL_VERSION', 'SEMANTIC_COLLISION')))
        AND (newer.source_revision > e.source_revision OR newer.status <> 'REJECTED'
             OR newer.payload_sha256 <> e.payload_sha256 OR newer.event_id < e.event_id)
  );
