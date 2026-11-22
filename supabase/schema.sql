-- Vamus cloud sync — Supabase schema.
--
-- Paste this whole file into the Supabase SQL editor once, for the project you
-- create at supabase.com (free tier is far more than enough: a library is a few
-- hundred KB of JSON). Then open Vamus → Settings → Cloud Sync and paste in the
-- project URL and anon key.
--
-- ---------------------------------------------------------------------------
-- Why RPCs and not a plain table with row-level security
-- ---------------------------------------------------------------------------
-- The anon key that ships in the app is public by design — anyone who installs
-- Vamus has it. So the table must not be reachable with it. A naive
-- `using (true)` RLS policy would let any holder of that key select every row
-- in the table, i.e. every user's library.
--
-- RLS cannot express "only the row whose id you already know", because it
-- cannot require the client to have filtered. So the table is not exposed at
-- all: RLS is on with no policies (which denies everything), the anon role is
-- granted nothing on it, and all access goes through two security-definer
-- functions that take the sync code as an argument. Knowing a code gets you
-- exactly one row; not knowing one gets you nothing, and there is no way to
-- enumerate.
--
-- The code itself is never stored. Only its SHA-256 is, so a dump of this
-- table cannot be turned back into working codes — it can only confirm a
-- guess, and the codes the app generates carry 130 bits of entropy.

create extension if not exists pgcrypto with schema extensions;

create table if not exists public.vamus_libraries (
  code_hash   text primary key,
  payload     jsonb       not null default '{}'::jsonb,
  -- Bumped on every accepted write. A client sends the rev it last saw; a
  -- mismatch means the other device wrote in between, and the push is
  -- rejected with the current state so the client can re-merge and retry.
  -- Without this, two devices saving at the same moment would silently
  -- overwrite each other.
  rev         bigint      not null default 0,
  updated_at  timestamptz not null default now(),
  -- Opaque per-install id, so a device can recognise its own writes and skip
  -- re-merging them. Not identifying: a random string generated on first run.
  updated_by  text
);

alter table public.vamus_libraries enable row level security;
-- No policies: with RLS on and none defined, every direct request is denied.
-- Only the security-definer functions below can reach the table.

revoke all on public.vamus_libraries from anon, authenticated;

-- Reject junk early, and cap the payload. 4MB is ~20x a large library; the
-- point is that a bug or a malicious client cannot fill the free tier.
create or replace function public.vamus_guard(p_code text)
returns text
language plpgsql
immutable
as $$
begin
  if p_code is null or length(p_code) < 20 or length(p_code) > 200 then
    raise exception 'invalid sync code';
  end if;
  return encode(extensions.digest(p_code, 'sha256'), 'hex');
end
$$;

-- ---------------------------------------------------------------------------
-- pull
-- ---------------------------------------------------------------------------
create or replace function public.vamus_pull(p_code text)
returns table (payload jsonb, rev bigint, updated_at timestamptz, updated_by text)
language plpgsql
security definer
set search_path = public, extensions
as $$
declare
  v_hash text := public.vamus_guard(p_code);
begin
  return query
    select l.payload, l.rev, l.updated_at, l.updated_by
      from public.vamus_libraries l
     where l.code_hash = v_hash;
  -- No row is not an error: it is what a brand-new sync code looks like. The
  -- client treats an empty result as "nothing on the server yet" and pushes.
end
$$;

-- ---------------------------------------------------------------------------
-- push
-- ---------------------------------------------------------------------------
-- Compare-and-set on rev. Returns conflict=true plus the current server state
-- rather than an error, because a conflict is the normal outcome of two
-- devices being used in the same minute and the client handles it by merging.
create or replace function public.vamus_push(
  p_code    text,
  p_payload jsonb,
  p_rev     bigint,
  p_device  text
)
returns table (ok boolean, conflict boolean, rev bigint, payload jsonb, updated_at timestamptz)
language plpgsql
security definer
set search_path = public, extensions
as $$
declare
  v_hash    text := public.vamus_guard(p_code);
  v_current record;
begin
  if p_payload is null or jsonb_typeof(p_payload) <> 'object' then
    raise exception 'payload must be a JSON object';
  end if;
  if pg_column_size(p_payload) > 4 * 1024 * 1024 then
    raise exception 'payload too large';
  end if;

  select l.rev, l.payload into v_current
    from public.vamus_libraries l
   where l.code_hash = v_hash
     for update;

  if not found then
    insert into public.vamus_libraries (code_hash, payload, rev, updated_at, updated_by)
    values (v_hash, p_payload, 1, now(), p_device);
    return query select true, false, 1::bigint, p_payload, now();
    return;
  end if;

  if coalesce(p_rev, -1) <> v_current.rev then
    return query
      select false, true, l.rev, l.payload, l.updated_at
        from public.vamus_libraries l
       where l.code_hash = v_hash;
    return;
  end if;

  update public.vamus_libraries l
     set payload    = p_payload,
         rev        = l.rev + 1,
         updated_at = now(),
         updated_by = p_device
   where l.code_hash = v_hash;

  return query
    select true, false, l.rev, l.payload, l.updated_at
      from public.vamus_libraries l
     where l.code_hash = v_hash;
end
$$;

-- ---------------------------------------------------------------------------
-- now-playing
-- ---------------------------------------------------------------------------
-- Kept out of the library payload on purpose. The playhead moves constantly,
-- and folding it into the library would mean a full-payload write (and a
-- merge, and a rev bump) every few seconds, which would both burn the free
-- tier and make real library conflicts far more likely. Last write wins here:
-- there is nothing to merge about "where the music is".
create table if not exists public.vamus_now_playing (
  code_hash  text primary key,
  state      jsonb       not null default '{}'::jsonb,
  updated_at timestamptz not null default now(),
  updated_by text
);

alter table public.vamus_now_playing enable row level security;
revoke all on public.vamus_now_playing from anon, authenticated;

create or replace function public.vamus_set_now_playing(
  p_code   text,
  p_state  jsonb,
  p_device text
)
returns void
language plpgsql
security definer
set search_path = public, extensions
as $$
declare
  v_hash text := public.vamus_guard(p_code);
begin
  if p_state is null or jsonb_typeof(p_state) <> 'object' then
    raise exception 'state must be a JSON object';
  end if;
  if pg_column_size(p_state) > 64 * 1024 then
    raise exception 'state too large';
  end if;

  insert into public.vamus_now_playing (code_hash, state, updated_at, updated_by)
  values (v_hash, p_state, now(), p_device)
  on conflict (code_hash) do update
    set state = excluded.state, updated_at = now(), updated_by = excluded.updated_by;
end
$$;

create or replace function public.vamus_get_now_playing(p_code text)
returns table (state jsonb, updated_at timestamptz, updated_by text)
language plpgsql
security definer
set search_path = public, extensions
as $$
declare
  v_hash text := public.vamus_guard(p_code);
begin
  return query
    select n.state, n.updated_at, n.updated_by
      from public.vamus_now_playing n
     where n.code_hash = v_hash;
end
$$;

-- ---------------------------------------------------------------------------
-- Grants: the anon role gets the four functions and nothing else.
-- ---------------------------------------------------------------------------
revoke all on function public.vamus_pull(text)                        from public;
revoke all on function public.vamus_push(text, jsonb, bigint, text)   from public;
revoke all on function public.vamus_get_now_playing(text)             from public;
revoke all on function public.vamus_set_now_playing(text, jsonb, text) from public;

grant execute on function public.vamus_pull(text)                        to anon, authenticated;
grant execute on function public.vamus_push(text, jsonb, bigint, text)   to anon, authenticated;
grant execute on function public.vamus_get_now_playing(text)             to anon, authenticated;
grant execute on function public.vamus_set_now_playing(text, jsonb, text) to anon, authenticated;
