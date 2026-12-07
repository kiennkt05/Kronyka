\echo baseline revealed bids ordered for the Kotlin engine
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM public.vickreybid
WHERE auction_id = '00000000-0000-4000-8000-030000000001' AND is_revealed
ORDER BY actual_bid DESC, created_at ASC;
\echo candidate qualifying top two rows
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM public.vickreybid
WHERE auction_id = '00000000-0000-4000-8000-030000000001' AND is_revealed AND actual_bid >= 1000
ORDER BY actual_bid DESC, created_at ASC LIMIT 2;
\echo exact timestamp and amount tie at the winning boundary
SELECT actual_bid, created_at, count(*) FROM public.vickreybid
WHERE auction_id = '00000000-0000-4000-8000-030000000001' AND is_revealed
GROUP BY actual_bid, created_at ORDER BY actual_bid DESC, created_at ASC LIMIT 1;
