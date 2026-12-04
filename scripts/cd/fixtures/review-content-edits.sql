CREATE FUNCTION review_test_id(n integer) RETURNS uuid LANGUAGE sql IMMUTABLE AS $$
    SELECT ('00000000-0000-0000-0000-' || lpad(n::text, 12, '0'))::uuid
$$;

INSERT INTO review.review_eligibilities (
    id, order_id, product_id, sku_id, owner_user_id, status, completed_at, expires_at, claimed_at
)
SELECT review_test_id(n), 'order-' || n, 'p-1', 'sku-1', review_test_id(n + 10),
       'CLAIMED', now(), now() + interval '30 days', now()
FROM generate_series(1, 4) AS n;

INSERT INTO review.reviews (
    id, eligibility_id, product_id, sku_id, author_display_name, rating, edit_count, updated_at
)
SELECT review_test_id(n), review_test_id(n), 'p-1', 'sku-1', 'QA', 4,
       CASE WHEN n = 4 THEN 0 ELSE 1 END, '2025-01-01T00:00:00Z'
FROM generate_series(1, 4) AS n;

CREATE FUNCTION review_test_append_edit(event_no integer, review_no integer, edit_second integer)
RETURNS void LANGUAGE sql AS $$
    INSERT INTO review.review_outbox (event_id, event_type, aggregate_type, aggregate_id, partition_key, payload, created_at)
    SELECT review_test_id(event_no), 'com.ecommerce.review.updated.v1', 'REVIEW', review_test_id(review_no)::text, 'p-1',
           jsonb_build_object('id', review_test_id(event_no)::text, 'specversion', '1.0', 'source', '/services/review',
                              'type', 'com.ecommerce.review.updated.v1', 'datacontenttype', 'application/json',
                              'subject', 'reviews/' || review_test_id(review_no)::text, 'dataschema', 'test',
                              'time', event_time, 'data', jsonb_build_object('product_id', 'p-1')),
           event_time
    FROM (SELECT date_trunc('day', now()) + edit_second * interval '1 second' AS event_time) AS event
$$;

DO $$
BEGIN
    PERFORM review_test_append_edit(1, 1, 1);
    PERFORM review_test_append_edit(2, 2, 2);
    PERFORM review_test_append_edit(3, 2, 3);
END $$;
