-- Profiles (docs/adr/0003-profiles-share-one-account.md): several people under one Kleer account, each with their own
-- watch progress, Watched marks and Library. Addons stay with the account. Edge functions only (RLS on, no policies).

-- The main profile's id is the account's own user id, so everything synced before profiles existed is its history.
create table public.profiles (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users (id) on delete cascade,
  name text not null check (char_length(name) between 1 and 20),
  color smallint not null default 0,
  position double precision not null default 0,
  created_at timestamptz not null default now()
);
create index profiles_user_idx on public.profiles (user_id);
alter table public.profiles enable row level security;

-- Which profile a session reads and writes. Null is the main profile (sessions opened before profiles existed).
-- No foreign key: a device whose profile was deleted elsewhere stays signed in, sees an empty history, and is asked
-- who's watching (the service answers its calls as for a profile that no longer exists).
alter table public.sessions add column profile_id uuid;

alter table public.library_items add column profile_id uuid;
update public.library_items set profile_id = user_id;
alter table public.library_items alter column profile_id set not null;
alter table public.library_items drop constraint library_items_pkey;
alter table public.library_items add primary key (user_id, profile_id, id);

-- Latest change wins per title, within one profile.
create function public.library_put(p_user uuid, p_profile uuid, p_items jsonb) returns void
language sql security definer set search_path = public as $$
  insert into library_items (user_id, profile_id, id, mtime, item)
  select distinct on (x->>'_id') p_user, p_profile, x->>'_id', (x->>'_mtime')::timestamptz, x
  from jsonb_array_elements(p_items) as x
  where x ? '_id' and x ? '_mtime'
  order by x->>'_id', (x->>'_mtime')::timestamptz desc
  on conflict (user_id, profile_id, id) do update
    set mtime = excluded.mtime, item = excluded.item
    where library_items.mtime <= excluded.mtime;
$$;
revoke all on function public.library_put(uuid, uuid, jsonb) from public, anon, authenticated;
grant execute on function public.library_put(uuid, uuid, jsonb) to service_role;

-- The function deployed before profiles keeps working (main profile) until the new one replaces it.
create or replace function public.library_put(p_user uuid, p_items jsonb) returns void
language sql security definer set search_path = public as $$
  select public.library_put(p_user, p_user, p_items);
$$;
