-- Review data for the browse CCU benchmark (docs/performance/browse-ccu-benchmark-plan.md).
--
-- Run against the review_service database AFTER Review's Flyway migrations. The product ids are the ACTIVE products of the
-- catalog that Search serves; scripts/ci/browse-ccu-seed-reviews.sh reads them from product_service and prepends the temp
-- table seed_product(rank, product_id) that this file expects. Rerunning replaces the previous benchmark rows
-- (order_id 'bench-%') and touches nothing else.
--
-- Shape: reviews per product follow a long-tail split (1% of products 300 reviews, next 9% 60, next 40% 12, the rest 3),
-- ratings skewed to 5 stars, ~300 character bodies, spread over the last year. No media rows: the signed-URL path is not
-- exercised by this benchmark.
\set ON_ERROR_STOP on
SET search_path TO review, public;

DELETE FROM reviews WHERE eligibility_id IN (SELECT id FROM review_eligibilities WHERE order_id LIKE 'bench-%');
DELETE FROM review_eligibilities WHERE order_id LIKE 'bench-%';
DELETE FROM product_rating_aggregates WHERE product_id IN (SELECT product_id FROM seed_product);

CREATE TEMP TABLE seed_review AS
SELECT p.product_id, p.rank, g AS n,
       md5('bench-eligibility-' || p.product_id || '-' || g)::uuid AS eligibility_id,
       now() - ((p.rank * 7 + g * 13) % 365) * interval '1 day' - g * interval '1 minute' AS at,
       abs(('x' || substr(md5(p.product_id || '-' || g), 1, 8))::bit(32)::int) % 100 AS h
FROM seed_product p
CROSS JOIN LATERAL generate_series(1, CASE
    WHEN p.rank <= (SELECT count(*) FROM seed_product) * 0.01 THEN 300
    WHEN p.rank <= (SELECT count(*) FROM seed_product) * 0.10 THEN 60
    WHEN p.rank <= (SELECT count(*) FROM seed_product) * 0.50 THEN 12
    ELSE 3 END) AS g;

INSERT INTO review_eligibilities (id, order_id, product_id, sku_id, owner_user_id, status, completed_at, expires_at, claimed_at,
                                  created_at, updated_at)
SELECT eligibility_id, 'bench-' || product_id || '-' || n, product_id, md5(product_id || '-sku')::uuid::text,
       md5('bench-user-' || ((rank * 131 + n) % 5000))::uuid, 'CLAIMED', at, at + interval '30 days', at + interval '1 day', at, at
FROM seed_review;

INSERT INTO reviews (id, eligibility_id, product_id, sku_id, author_display_name, rating, content, status, has_media,
                     created_at, updated_at)
SELECT md5('bench-review-' || eligibility_id)::uuid, eligibility_id, product_id, md5(product_id || '-sku')::uuid::text,
       'Người mua ' || ((rank * 131 + n) % 5000),
       CASE WHEN h < 60 THEN 5 WHEN h < 85 THEN 4 WHEN h < 93 THEN 3 WHEN h < 97 THEN 2 ELSE 1 END,
       'Sản phẩm dùng ổn, giao hàng đúng hẹn. ' || repeat('Chất lượng đúng như mô tả, đóng gói cẩn thận, sẽ ủng hộ lần sau. ', 3),
       'APPROVED', false, at + interval '1 day', at + interval '1 day'
FROM seed_review;

INSERT INTO product_rating_aggregates (product_id, total_1_star, total_2_star, total_3_star, total_4_star, total_5_star,
                                       total_with_media, total_reviews, average_rating)
SELECT product_id,
       count(*) FILTER (WHERE rating = 1), count(*) FILTER (WHERE rating = 2), count(*) FILTER (WHERE rating = 3),
       count(*) FILTER (WHERE rating = 4), count(*) FILTER (WHERE rating = 5),
       0, count(*), round(avg(rating)::numeric, 2)
FROM reviews WHERE product_id IN (SELECT product_id FROM seed_product) AND status = 'APPROVED'
GROUP BY product_id;

SELECT (SELECT count(*) FROM seed_product) AS products, count(*) AS reviews, max(c) AS max_per_product
FROM (SELECT count(*) AS c FROM reviews WHERE product_id IN (SELECT product_id FROM seed_product) GROUP BY product_id) t;
