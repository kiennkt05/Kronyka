-- B05: stored outcome of one settlement run (variable run). One line, fields separated by '|':
-- auctions, settled, settled by exactly one committed write, no write, more than one write, wrong result,
-- still due and unsettled, lag p50 / p95 / max in seconds (first committed write minus reveal deadline).
SET TIME ZONE 'UTC';
WITH run_auction AS (
    SELECT * FROM public.auction WHERE title LIKE 'B05 settlement ' || :'run' || ' %'
), terminal AS (
    SELECT auction_id, count(*) AS writes, min(written_at) AS first_at
    FROM b05_terminal_write WHERE auction_id IN (SELECT id FROM run_auction) GROUP BY auction_id
), joined AS (
    SELECT a.status, a.winner_id, a.second_bidder_id, a.final_price, a.reveal_end_time,
           coalesce(t.writes, 0) AS writes,
           extract(epoch FROM t.first_at - (a.reveal_end_time AT TIME ZONE 'UTC')) AS lag_s
    FROM run_auction AS a LEFT JOIN terminal AS t ON t.auction_id = a.id
)
SELECT count(*),
       count(*) FILTER (WHERE status = 'SETTLED'),
       count(*) FILTER (WHERE writes = 1),
       count(*) FILTER (WHERE writes = 0),
       count(*) FILTER (WHERE writes > 1),
       count(*) FILTER (WHERE status = 'SETTLED' AND (
           winner_id IS DISTINCT FROM (SELECT id FROM public.users WHERE username = 'b05_user_2')
           OR second_bidder_id IS DISTINCT FROM (SELECT id FROM public.users WHERE username = 'b05_user_1')
           OR final_price IS DISTINCT FROM 150000)),
       count(*) FILTER (WHERE status <> 'SETTLED' AND reveal_end_time <= clock_timestamp()::timestamp),
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY lag_s)::numeric, 2),
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY lag_s)::numeric, 2),
       round(max(lag_s)::numeric, 2)
FROM joined;
