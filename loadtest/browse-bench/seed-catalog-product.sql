-- Additive synthetic catalog for the browse CCU benchmark, for the SHARED stack's product_service database.
-- Unlike loadtest/pdp-bench/seed/product.sql (which empties the catalog and belongs on an isolated database) this file never
-- touches a row it did not create: every id derives from md5('bz-...'), every slug starts with 'bench-', categories and
-- attributes carry their own 'bz-' / 'bench-' codes. Rerunning replaces only those rows; :products = 0 removes them.
--
--   psql -v products=10000 -f seed-catalog-product.sql      (scripts/ci/browse-ccu-seed-catalog.sh does this)
--
-- Shape follows the isolated bench: 3-level tree (4 x 4 x 5 = 80 leaves), 1-4 ACTIVE SKUs per product (20% on a markdown
-- price), 4-8 product images plus one per SKU, ~700 character description.
-- Rows are written straight into the tables, so no outbox event is produced: Search learns about them from a full reindex.
\set ON_ERROR_STOP on

-- Product's export walks ids in ascending order up to a UUIDv7 bound taken when the export starts, so a row whose id sorts past
-- that bound is silently left out of Search. md5-derived ids are uniformly random and almost all sort past it; these keep the
-- 01a0 time prefix of the existing catalog (below the bound), version 7 and variant 8, and take the rest from md5(label).
CREATE FUNCTION pg_temp.bz_uuid(label text) RETURNS uuid LANGUAGE sql IMMUTABLE AS $$
    SELECT ('01a0' || substr(h, 1, 4) || '-' || substr(h, 5, 4) || '-7' || substr(h, 9, 3) || '-8' || substr(h, 12, 3) || '-'
            || substr(h, 15, 12))::uuid FROM (SELECT md5(label) AS h) t
$$;

BEGIN;

DELETE FROM product_media WHERE product_id IN (SELECT product_id FROM products WHERE slug LIKE 'bench-p-%');
DELETE FROM product_skus WHERE product_id IN (SELECT product_id FROM products WHERE slug LIKE 'bench-p-%');
DELETE FROM products WHERE slug LIKE 'bench-p-%';
DELETE FROM category_attributes WHERE category_id IN (SELECT category_id FROM categories WHERE slug LIKE 'bench-%');
DELETE FROM categories WHERE slug LIKE 'bench-%' AND parent_id IS NOT NULL AND slug LIKE 'bench-danh-muc-%';
DELETE FROM categories WHERE slug LIKE 'bench-nhom-%';
DELETE FROM categories WHERE slug LIKE 'bench-nganh-hang-%';
DELETE FROM attributes WHERE code LIKE 'bz-%';

CREATE TEMP TABLE leaf AS
SELECT row_number() OVER (ORDER BY r, m, l) - 1 AS leaf_no, r, m, l FROM
    generate_series(1, 4) r, generate_series(1, 4) m, generate_series(1, 5) l;

INSERT INTO categories (category_id, parent_id, name, slug)
SELECT pg_temp.bz_uuid('bz-cat-r' || r), NULL, 'Ngành hàng benchmark ' || r, 'bench-nganh-hang-' || r FROM generate_series(1, 4) r
WHERE :products > 0;
INSERT INTO categories (category_id, parent_id, name, slug)
SELECT pg_temp.bz_uuid('bz-cat-r' || r || '-m' || m), pg_temp.bz_uuid('bz-cat-r' || r), 'Nhóm benchmark ' || r || '.' || m,
       'bench-nhom-' || r || '-' || m
FROM generate_series(1, 4) r, generate_series(1, 4) m WHERE :products > 0;
INSERT INTO categories (category_id, parent_id, name, slug)
SELECT pg_temp.bz_uuid('bz-cat-r' || r || '-m' || m || '-l' || l), pg_temp.bz_uuid('bz-cat-r' || r || '-m' || m),
       'Danh mục benchmark ' || r || '.' || m || '.' || l, 'bench-danh-muc-' || r || '-' || m || '-' || l
FROM leaf WHERE :products > 0;

INSERT INTO attributes (attribute_id, code, name, value_type)
SELECT pg_temp.bz_uuid('bz-attr-' || a.code), 'bz-' || a.code, a.label, 'TEXT'
FROM (VALUES ('thuong-hieu', 'Thương hiệu'), ('chat-lieu', 'Chất liệu'), ('mau-sac', 'Màu sắc'), ('kich-co', 'Kích cỡ')) AS a(code, label)
WHERE :products > 0;

INSERT INTO category_attributes (category_id, attribute_id, is_required, is_variant)
SELECT pg_temp.bz_uuid('bz-cat-r' || r || '-m' || m || '-l' || l), pg_temp.bz_uuid('bz-attr-' || a.code), false, a.variant
FROM leaf, (VALUES ('thuong-hieu', false), ('chat-lieu', false), ('mau-sac', true), ('kich-co', true)) AS a(code, variant)
WHERE :products > 0;

INSERT INTO products (product_id, category_id, name, slug, description, attributes_json, status, catalog_revision)
SELECT pg_temp.bz_uuid('bz-p-' || i),
       (SELECT pg_temp.bz_uuid('bz-cat-r' || r || '-m' || m || '-l' || l) FROM leaf WHERE leaf_no = i % 80),
       'Sản phẩm benchmark ' || i,
       'bench-p-' || lpad(i::text, 6, '0'),
       repeat('Mô tả sản phẩm benchmark số ' || i || ', chất liệu bền, đóng gói cẩn thận, giao nhanh. ', 9),
       jsonb_build_object('bz-thuong-hieu', 'Thương hiệu ' || (1 + i % 8), 'bz-chat-lieu', 'cotton pha ' || (i % 7) || '%'),
       'ACTIVE', 1 + i % 5
FROM generate_series(1, :products) i;

INSERT INTO product_skus (sku_id, product_id, sku_code, base_price_vnd, selling_price_vnd, status, variant_attributes_json)
SELECT pg_temp.bz_uuid('bz-s-' || i || '-' || k), pg_temp.bz_uuid('bz-p-' || i),
       'BENCH-' || i || '-' || k,
       (100000 + (i * 7919 + k * 104729) % 1900000) / 1000 * 1000,
       CASE WHEN (i + k) % 5 = 0
            THEN (100000 + (i * 7919 + k * 104729) % 1900000) / 1000 * 800
            ELSE (100000 + (i * 7919 + k * 104729) % 1900000) / 1000 * 1000 END,
       'ACTIVE',
       jsonb_build_object('bz-mau-sac', (ARRAY['den', 'trang', 'do', 'xanh', 'vang'])[1 + (i + k) % 5],
                          'bz-kich-co', (ARRAY['s', 'm', 'l', 'xl'])[k])
FROM generate_series(1, :products) i, generate_series(1, 4) k
WHERE k <= 1 + i % 4;

INSERT INTO product_media (media_id, product_id, sku_id, media_type, storage_key, alt_text, sort_order)
SELECT pg_temp.bz_uuid('bz-m-' || i || '-' || n), pg_temp.bz_uuid('bz-p-' || i), NULL, 'IMAGE',
       'products/' || md5('bz-p-' || i) || '/gallery-' || n || '.jpg', 'Ảnh ' || n || ' của sản phẩm ' || i, n
FROM generate_series(1, :products) i, generate_series(1, 8) n
WHERE n <= 4 + i % 5;

INSERT INTO product_media (media_id, product_id, sku_id, media_type, storage_key, alt_text, sort_order)
SELECT pg_temp.bz_uuid('bz-ms-' || s.sku_id), s.product_id, s.sku_id, 'IMAGE',
       'products/' || s.product_id || '/sku-' || s.sku_code || '.jpg', 'Ảnh ' || s.sku_code, 0
FROM product_skus s WHERE s.sku_code LIKE 'BENCH-%';

COMMIT;

SELECT (SELECT count(*) FROM products WHERE slug LIKE 'bench-p-%') AS bench_products,
       (SELECT count(*) FROM product_skus WHERE sku_code LIKE 'BENCH-%') AS bench_skus,
       (SELECT count(*) FROM products WHERE slug NOT LIKE 'bench-p-%') AS other_products;
