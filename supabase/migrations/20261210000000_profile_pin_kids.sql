-- Profile PIN and kids profile (feature 21). Non-destructive: three nullable columns and a timestamp on profiles.
-- The app checks the PIN itself (a PIN is not strong security: it keeps one person's list private and children in
-- their profile), so the service stores only the app's salted hash ("p1$iterations$salt$hash") and never a PIN.
-- Null everywhere means what profiles mean today: no PIN, not a kids profile.
alter table public.profiles add column if not exists pin_hash text check (pin_hash is null or char_length(pin_hash) <= 200);
alter table public.profiles add column if not exists kids boolean;
-- The kids limit's rung: 'little' (G, TV-Y), 'kids' (up to PG, TV-PG), 'teens' (up to PG-13, TV-14).
alter table public.profiles add column if not exists max_rating text check (max_rating is null or max_rating in ('little', 'kids', 'teens'));
-- When the app last changed these (its clock, milliseconds): the newer copy wins between devices and the service.
alter table public.profiles add column if not exists guard_updated_at bigint;
