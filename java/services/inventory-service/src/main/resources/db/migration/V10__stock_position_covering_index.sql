-- Covering index so allocation preview reads available_to_sell via Index-Only Scan without heap fetches.
CREATE INDEX IF NOT EXISTS idx_stock_position_sku_covering
    ON stock_position (sku_id, warehouse_id)
    INCLUDE (available_to_sell);
