-- One-off repair of review_service after the first run of browse-ccu-seed-reviews.sh on the shared stack (2026-10-30), which
-- (a) added ~400 benchmark reviews ('bench-%' eligibilities) to the 34 REAL active products, and
-- (b) rebuilt those products' product_rating_aggregates with review_revision = 1, below the revision Search already indexed,
--     which makes a Search full reindex refuse to cut over ("sample diff found 12 of 106 sampled SKUs wrong").
--
-- Scope: only products that currently have 'bench-%' reviews. Their benchmark reviews are removed, and their aggregates are
-- recomputed from the APPROVED reviews that remain, with review_revision 1000 (above anything indexed; Review keeps counting up
-- from there). A product left with no APPROVED review gets no aggregate row, which Review reports as zero counters.
-- Aggregates of every other product are untouched. The seed script has since been restricted to slug 'bench-p-%' products.
--
--   docker exec -i postgres psql -U postgres -d review_service -v ON_ERROR_STOP=1 -f - < loadtest/browse-bench/repair-real-product-reviews.sql
\set ON_ERROR_STOP on
SET search_path TO review, public;
BEGIN;

CREATE TEMP TABLE touched AS SELECT DISTINCT product_id FROM review_eligibilities WHERE order_id LIKE 'bench-%';
SELECT count(*) AS touched_products FROM touched;

DELETE FROM reviews WHERE eligibility_id IN (SELECT id FROM review_eligibilities WHERE order_id LIKE 'bench-%');
DELETE FROM review_eligibilities WHERE order_id LIKE 'bench-%';

DELETE FROM product_rating_aggregates WHERE product_id IN (SELECT product_id FROM touched);
INSERT INTO product_rating_aggregates (product_id, total_1_star, total_2_star, total_3_star, total_4_star, total_5_star,
                                       total_with_media, total_reviews, average_rating, review_revision)
SELECT product_id,
       count(*) FILTER (WHERE rating = 1), count(*) FILTER (WHERE rating = 2), count(*) FILTER (WHERE rating = 3),
       count(*) FILTER (WHERE rating = 4), count(*) FILTER (WHERE rating = 5),
       count(*) FILTER (WHERE has_media), count(*), round(avg(rating)::numeric, 2), 1000
FROM reviews WHERE status = 'APPROVED' AND product_id IN (SELECT product_id FROM touched) GROUP BY product_id;

COMMIT;
SELECT (SELECT count(*) FROM reviews) AS reviews, (SELECT count(*) FROM product_rating_aggregates) AS aggregates,
       (SELECT count(*) FROM review_eligibilities WHERE order_id LIKE 'bench-%') AS bench_rows_left;
