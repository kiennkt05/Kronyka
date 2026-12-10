-- B05 settlement fixture on a disposable deployment. Variables: run (tag), auctions, due_in (seconds).
-- <auctions> Vickrey auctions whose reveal phase ends <due_in> seconds from now, each with two revealed
-- bids: b05_user_1 150000 and b05_user_2 300000, reserve 1000. Expected settlement of each: winner
-- b05_user_2, second bidder b05_user_1, price 150000. Needs sql/b05-users.sql first.
-- Timestamps are stored as UTC wall-clock time, as the application does.
SET TIME ZONE 'UTC';

WITH due AS (
    SELECT (clock_timestamp() + make_interval(secs => :due_in))::timestamp AS at
), seller AS (
    SELECT id FROM public.users WHERE username = 'b05_user_0'
), new_auction AS (
    INSERT INTO public.auction (id, seller_id, title, type, status, reserve_price, start_time,
                                commit_end_time, reveal_end_time, end_time, version, created_at)
    SELECT gen_random_uuid(), seller.id, 'B05 settlement ' || :'run' || ' ' || i, 'VICKREY', 'COMMIT', 1000,
           due.at - INTERVAL '2 hours', due.at - INTERVAL '1 hour', due.at, due.at, 0, clock_timestamp()::timestamp
    FROM generate_series(1, :auctions) AS i, due, seller
    RETURNING id
)
INSERT INTO public.vickreybid (id, auction_id, bidder_id, blind_hash, lockup_deposit, actual_bid,
                               is_revealed, created_at, revealed_at)
SELECT gen_random_uuid(), a.id, u.id, repeat('0', 64), b.amount, b.amount, true,
       clock_timestamp()::timestamp - INTERVAL '90 minutes', clock_timestamp()::timestamp - INTERVAL '30 minutes'
FROM new_auction AS a
CROSS JOIN (VALUES ('b05_user_1', 150000), ('b05_user_2', 300000)) AS b (username, amount)
JOIN public.users AS u ON u.username = b.username;
