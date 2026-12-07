\echo first page
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM public.auction ORDER BY created_at DESC, id DESC LIMIT 20;
\echo deep page
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM public.auction ORDER BY created_at DESC, id DESC LIMIT 20 OFFSET :deep;
\echo filtered page
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM public.auction
    WHERE type = 'DUTCH' AND status = 'ACTIVE' AND end_time > CURRENT_TIMESTAMP
    ORDER BY created_at DESC, id DESC LIMIT 20 OFFSET :deep;
\echo exact count
EXPLAIN (ANALYZE, BUFFERS) SELECT count(*) FROM public.auction
    WHERE type = 'DUTCH' AND status = 'ACTIVE' AND end_time > CURRENT_TIMESTAMP;
\echo settlement scan with application predicate
PREPARE pending(varchar, varchar, varchar, timestamp) AS SELECT * FROM public.auction
    WHERE type = $1 AND status NOT IN ($2, $3) AND reveal_end_time <= $4
    ORDER BY reveal_end_time LIMIT 50;
SET plan_cache_mode = force_custom_plan;
EXPLAIN (ANALYZE, BUFFERS) EXECUTE pending('VICKREY', 'SETTLED', 'CANCELLED', TIMESTAMP '2026-12-01');
SET plan_cache_mode = force_generic_plan;
EXPLAIN (ANALYZE, BUFFERS) EXECUTE pending('VICKREY', 'SETTLED', 'CANCELLED', TIMESTAMP '2026-12-01');
DEALLOCATE pending;
\echo auction table index sizes
SELECT indexrelname, pg_relation_size(indexrelid) AS bytes
FROM pg_stat_user_indexes WHERE relid = 'public.auction'::regclass ORDER BY indexrelname;
\echo insert 1000 representative Dutch rows and roll back
BEGIN;
EXPLAIN (ANALYZE, BUFFERS, WAL) INSERT INTO public.auction (
    id, seller_id, title, type, status, start_price, floor_price, step_decrement, step_interval_seconds,
    start_time, end_time, version, created_at
)
SELECT gen_random_uuid(), '00000000-0000-4000-8000-010000000000', 'Write probe', 'DUTCH', 'ACTIVE',
       2000, 1000, 100, 86400, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + INTERVAL '4 hours', 0, CURRENT_TIMESTAMP
FROM generate_series(1, 1000);
ROLLBACK;
