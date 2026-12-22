\if :{?actor_count}
\else
\set actor_count 0
\endif
BEGIN;
SET LOCAL TIME ZONE 'UTC';
TRUNCATE public.vickreybid, public.auction, public.users;

INSERT INTO public.users (id, username, password_hash, full_name, created_at)
SELECT ('00000000-0000-4000-8000-01' || lpad(i::text, 10, '0'))::uuid,
       CASE WHEN i = 0 THEN 'bench_seller' ELSE 'bench_buyer_' || i END,
       '$2a$10$abcdefghijklmnopqrstuuihNnNwSwCbAgUDWXRCe1AzKBDqzAS.i',
       'Benchmark Actor ' || i, TIMESTAMP '2026-01-01'
FROM generate_series(0, greatest(50, :actor_count)) AS i;

WITH fixtures AS (
    SELECT i, '02' AS kind FROM generate_series(1, :dataset_size) AS i
    UNION ALL SELECT i, '03' FROM generate_series(1, :fixture_vus) AS i
    UNION ALL SELECT i, '04' FROM generate_series(1, :fixture_vus) AS i
)
INSERT INTO public.auction (
    id, seller_id, title, type, status, start_price, floor_price, step_decrement,
    step_interval_seconds, reserve_price, start_time, commit_end_time, reveal_end_time,
    end_time, version, created_at
)
SELECT ('00000000-0000-4000-8000-' || kind || lpad(i::text, 10, '0'))::uuid,
       '00000000-0000-4000-8000-010000000000',
       'Benchmark ' || kind || '-' || i,
       CASE WHEN kind = '02' THEN 'DUTCH' ELSE 'VICKREY' END,
       CASE WHEN kind = '02' THEN 'ACTIVE' ELSE 'COMMIT' END,
       CASE WHEN kind = '02' THEN 2000 END,
       CASE WHEN kind = '02' THEN 1000 END,
       CASE WHEN kind = '02' THEN 100 END,
       CASE WHEN kind = '02' THEN 86400 END,
       CASE WHEN kind <> '02' THEN 1000 END,
       CURRENT_TIMESTAMP - INTERVAL '2 hours',
       CASE kind WHEN '03' THEN CURRENT_TIMESTAMP + INTERVAL '2 hours'
                 WHEN '04' THEN CURRENT_TIMESTAMP - INTERVAL '1 hour' END,
       CASE WHEN kind <> '02' THEN CURRENT_TIMESTAMP + INTERVAL '4 hours' END,
       CURRENT_TIMESTAMP + INTERVAL '4 hours',
       0,
       TIMESTAMP '2026-01-01' + ((i - 1) / 5) * INTERVAL '1 second'
FROM fixtures;

INSERT INTO public.vickreybid (
    id, auction_id, bidder_id, blind_hash, lockup_deposit, created_at
)
SELECT ('00000000-0000-4000-8000-05' || lpad(i::text, 10, '0'))::uuid,
       ('00000000-0000-4000-8000-04' || lpad(i::text, 10, '0'))::uuid,
       ('00000000-0000-4000-8000-01' || lpad(coalesce(1 + (i - 1) % nullif(:actor_count, 0), 2)::text, 10, '0'))::uuid,
       encode(sha256(convert_to('1700_benchmark-reveal-' || i, 'UTF8')), 'hex'),
       1700, TIMESTAMP '2026-01-01'
FROM generate_series(1, :fixture_vus) AS i;
COMMIT;
ANALYZE public.auction, public.users, public.vickreybid;
