INSERT INTO campaigns (id, code, name, publication_status, start_time, end_time, created_by, updated_by)
VALUES (1, 'campaign', 'Campaign', 'PUBLISHED', now() - interval '1 day', now() + interval '1 day', 'qa', 'qa');

INSERT INTO promotions (
    id, campaign_id, code, name, distribution_mode, discount_type, discount_value,
    conditions_rule, rule_schema_version, validity_mode
) VALUES (1, 1, 'promotion', 'Promotion', 'PUBLIC_SAVE', 'FIXED_VND', 100, '{}', 1, 'CAMPAIGN_END');

INSERT INTO user_coupon_wallets (id, user_id, promotion_id, status, saved_at, expired_at)
VALUES (1, '00000000-0000-0000-0000-000000000001', 1, 'SAVED', now(), now() + interval '1 day');

INSERT INTO promotion_command_receipts (
    id, operation_type, idempotency_key, promotion_id, order_id, wallet_id,
    request_hash, amount_vnd, result_code, resulting_wallet_status, response_payload,
    completed_at, retain_until
) VALUES (gen_random_uuid(), 'CANCEL_CONFIRMED', 'legacy-cancel', 1, 1, 1,
          repeat('a', 64), 100, 'APPLIED', 'SAVED', '{}', now() - interval '1 day', now() + interval '1 day');
