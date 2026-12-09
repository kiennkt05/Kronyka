-- Run with psql in autocommit mode. The index preserves the existing sort order.
CREATE INDEX CONCURRENTLY idx_auction_created_id ON public.auction (created_at DESC, id DESC);
