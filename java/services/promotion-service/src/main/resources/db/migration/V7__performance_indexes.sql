-- Wave 3 performance indexes for wallet discovery, reconciliation and receipt lookback.
CREATE INDEX IF NOT EXISTS idx_user_coupon_wallets_user_status_id
    ON user_coupon_wallets (user_id, status, id);

CREATE INDEX IF NOT EXISTS idx_user_coupon_wallets_updated_at
    ON user_coupon_wallets (updated_at);

CREATE INDEX IF NOT EXISTS idx_promotion_command_receipts_completed_at
    ON promotion_command_receipts (completed_at);
