TRUNCATE public.vickreybid;
INSERT INTO public.users (id, username, password_hash, full_name, created_at)
SELECT ('00000000-0000-4000-8000-08' || lpad(i::text, 10, '0'))::uuid,
       'benchmark_top_bidder_' || i::text, 'unused', 'SQL probe bidder', TIMESTAMP '2026-01-01'
FROM generate_series(1, :bids) AS i
ON CONFLICT (id) DO NOTHING;
INSERT INTO public.vickreybid (
    id, auction_id, bidder_id, blind_hash, lockup_deposit, actual_bid, is_revealed, created_at, revealed_at
)
SELECT ('00000000-0000-4000-8000-09' || lpad(i::text, 10, '0'))::uuid,
       '00000000-0000-4000-8000-030000000001',
       ('00000000-0000-4000-8000-08' || lpad(i::text, 10, '0'))::uuid,
       repeat('0', 64), 2500,
       CASE WHEN i <= 3 THEN 2500 WHEN i % 5 <> 0 THEN 400 + (i % 2000) END,
       i % 5 <> 0,
       TIMESTAMP '2026-01-01' + ((i - 1) / 5) * INTERVAL '1 second',
       CASE WHEN i % 5 <> 0 THEN TIMESTAMP '2026-01-02' END
FROM generate_series(1, :bids) AS i;
VACUUM ANALYZE public.vickreybid;
