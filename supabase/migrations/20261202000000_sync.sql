-- Kleer account sync (docs/superpowers/specs/2026-12-02-tv-phone-sync.md).
-- Only the edge functions (service role) touch these tables: RLS is on with no policies.

create table public.sessions (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users (id) on delete cascade,
  key_hash text not null unique,
  device text,
  created_at timestamptz not null default now(),
  last_seen_at timestamptz not null default now(),
  revoked_at timestamptz
);
create index sessions_user_idx on public.sessions (user_id);

create table public.library_items (
  user_id uuid not null references auth.users (id) on delete cascade,
  id text not null,
  mtime timestamptz not null,
  item jsonb not null,
  primary key (user_id, id)
);

create table public.addons (
  user_id uuid not null references auth.users (id) on delete cascade,
  key text not null,
  descriptor_enc text,
  enabled boolean not null default true,
  removed boolean not null default false,
  position double precision not null default 0,
  mtime timestamptz not null,
  primary key (user_id, key)
);

create table public.tv_sign_ins (
  code text primary key,
  poll_secret_hash text not null,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null,
  approved_user uuid references auth.users (id) on delete cascade,
  delivered boolean not null default false
);

create table public.one_time_tokens (
  token_hash text primary key,
  user_id uuid not null references auth.users (id) on delete cascade,
  expires_at timestamptz not null,
  used boolean not null default false
);

alter table public.sessions enable row level security;
alter table public.library_items enable row level security;
alter table public.addons enable row level security;
alter table public.tv_sign_ins enable row level security;
alter table public.one_time_tokens enable row level security;

-- Latest change wins per title: an incoming item replaces the stored one only when it is at least as new.
create function public.library_put(p_user uuid, p_items jsonb) returns void
language sql security definer set search_path = public as $$
  insert into library_items (user_id, id, mtime, item)
  select distinct on (x->>'_id') p_user, x->>'_id', (x->>'_mtime')::timestamptz, x
  from jsonb_array_elements(p_items) as x
  where x ? '_id' and x ? '_mtime'
  order by x->>'_id', (x->>'_mtime')::timestamptz desc
  on conflict (user_id, id) do update
    set mtime = excluded.mtime, item = excluded.item
    where library_items.mtime <= excluded.mtime;
$$;
revoke all on function public.library_put(uuid, jsonb) from public, anon, authenticated;

-- Key for encrypting addon settings (debrid keys) at rest. Generated inside the database; only the
-- edge functions (service role) can read it.
select vault.create_secret(encode(extensions.gen_random_bytes(32), 'base64'), 'kleer_addon_key', 'AES-GCM key for addons.descriptor_enc');

create function public.kleer_addon_key() returns text
language sql security definer set search_path = public, vault as $$
  select decrypted_secret from vault.decrypted_secrets where name = 'kleer_addon_key';
$$;
revoke all on function public.kleer_addon_key() from public, anon, authenticated;
grant execute on function public.kleer_addon_key() to service_role;
grant execute on function public.library_put(uuid, jsonb) to service_role;
