-- Availability rows for the SKUs of seed-catalog-product.sql, for the SHARED stack's inventory_service database. Additive:
-- only rows whose sku_id derives from md5('bz-s-...') are replaced. 85% of SKUs in stock, evaluated now, so every PDP
-- response carries a known IN_STOCK/OUT_OF_STOCK and the Inventory section is AVAILABLE.
--
--   psql -v products=10000 -v clean_to=100000 -f seed-catalog-inventory.sql
--   :products   number of products to create (0 = only remove)      :clean_to  largest product number ever seeded
\set ON_ERROR_STOP on

-- Same ids as seed-catalog-product.sql (see the note there on why they are UUIDv7-shaped).
CREATE FUNCTION pg_temp.bz_uuid(label text) RETURNS uuid LANGUAGE sql IMMUTABLE AS $$
    SELECT ('01a0' || substr(h, 1, 4) || '-' || substr(h, 5, 4) || '-7' || substr(h, 9, 3) || '-8' || substr(h, 12, 3) || '-'
            || substr(h, 15, 12))::uuid FROM (SELECT md5(label) AS h) t
$$;

BEGIN;

DELETE FROM sku_availability_state
WHERE sku_id IN (SELECT pg_temp.bz_uuid('bz-s-' || i || '-' || k)::text FROM generate_series(1, :clean_to) i, generate_series(1, 4) k);
DELETE FROM search_projection_readiness
WHERE sku_id IN (SELECT pg_temp.bz_uuid('bz-s-' || i || '-' || k)::text FROM generate_series(1, :clean_to) i, generate_series(1, 4) k);

INSERT INTO sku_availability_state (sku_id, is_in_stock, availability_revision, evaluated_at)
SELECT pg_temp.bz_uuid('bz-s-' || i || '-' || k)::text, (i * 4 + k) % 20 >= 3, 1, now()
FROM generate_series(1, :products) i, generate_series(1, 4) k
WHERE k <= 1 + i % 4;

-- Search's snapshot export only lists SKUs registered here (the catalog_revision is the product's, as in seed-catalog-product.sql).
INSERT INTO search_projection_readiness (sku_id, catalog_revision, registered_at)
SELECT pg_temp.bz_uuid('bz-s-' || i || '-' || k)::text, 1 + i % 5, now()
FROM generate_series(1, :products) i, generate_series(1, 4) k
WHERE k <= 1 + i % 4;
COMMIT;

SELECT count(*) AS availability_rows FROM sku_availability_state;
