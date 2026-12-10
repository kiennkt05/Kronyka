-- B05 audit on a disposable deployment: a trigger records every committed write of a terminal auction
-- status (SETTLED, CANCELLED, SOLD) with its time. A rolled-back write leaves no row; a write that repeats
-- a terminal status is recorded again. Idempotent; it stays installed and only appends rows.
CREATE TABLE IF NOT EXISTS b05_terminal_write (
    seq BIGSERIAL PRIMARY KEY,
    auction_id UUID NOT NULL,
    status TEXT NOT NULL,
    winner_id UUID,
    final_price BIGINT,
    written_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE OR REPLACE FUNCTION b05_record_terminal_write() RETURNS trigger LANGUAGE plpgsql AS $fn$
BEGIN
    IF NEW.status IN ('SETTLED', 'CANCELLED', 'SOLD') THEN
        INSERT INTO b05_terminal_write (auction_id, status, winner_id, final_price)
        VALUES (NEW.id, NEW.status, NEW.winner_id, NEW.final_price);
    END IF;
    RETURN NEW;
END
$fn$;

CREATE OR REPLACE TRIGGER b05_terminal_write AFTER INSERT OR UPDATE ON public.auction
    FOR EACH ROW EXECUTE FUNCTION b05_record_terminal_write();
