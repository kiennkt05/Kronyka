-- Keep a mix of persisted Vickrey states to exercise the actual scheduler predicate.
UPDATE public.auction
SET type = 'VICKREY',
    status = CASE WHEN substring(id::text FROM 36)::int = 5 THEN 'COMMIT'
                  WHEN substring(id::text FROM 36)::int = 7 THEN 'REVEAL'
                  ELSE 'SETTLED' END,
    reserve_price = 1000,
    start_time = TIMESTAMP '2026-11-01',
    commit_end_time = TIMESTAMP '2026-11-02',
    reveal_end_time = TIMESTAMP '2026-11-03' + (created_at - TIMESTAMP '2026-01-01'),
    end_time = TIMESTAMP '2026-11-03' + (created_at - TIMESTAMP '2026-01-01'),
    start_price = NULL, floor_price = NULL, step_decrement = NULL, step_interval_seconds = NULL
WHERE substring(id::text FROM 36)::int IN (1, 3, 5, 7, 9);
VACUUM ANALYZE public.auction;
