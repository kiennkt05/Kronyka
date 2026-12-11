-- B05 accounts on a disposable deployment: seller b05_user_0 and buyers b05_user_1 .. b05_user_<buyers>.
-- Password KronykaLocalBenchmark42: the bcrypt hash of Member 1's benchmark seed (src/test/k6/seed/reset.sql).
INSERT INTO public.users (id, username, password_hash, full_name, created_at)
SELECT ('00000000-0000-4000-8000-05' || lpad(i::text, 10, '0'))::uuid,
       'b05_user_' || i,
       '$2a$10$abcdefghijklmnopqrstuuihNnNwSwCbAgUDWXRCe1AzKBDqzAS.i',
       'B05 actor ' || i,
       (clock_timestamp() AT TIME ZONE 'UTC')
FROM generate_series(0, :buyers) AS i
ON CONFLICT DO NOTHING;
