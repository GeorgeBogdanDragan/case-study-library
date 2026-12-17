-- Simulare Managerială · colectarea deciziilor de pe telefoane
-- Se rulează o singură dată în Supabase › SQL Editor (proiectul Case Study Library).
-- Tabelele sunt separate de cele ale bibliotecii (prefix sm_).

create table if not exists public.sm_games (
  code text primary key check (code ~ '^[A-Za-z0-9]{6,20}$'),
  secret_hash text not null,
  created_at timestamptz not null default now()
);

create table if not exists public.sm_decizii (
  id bigint generated always as identity primary key,
  code text not null references public.sm_games(code) on delete cascade,
  team int not null check (team between 1 and 30),
  luna int not null check (luna between 1 and 12),
  token text not null check (length(token) between 4 and 20),
  name text check (length(name) <= 60),
  d jsonb not null check (pg_column_size(d) < 2000),
  created_at timestamptz not null default now()
);
create index if not exists sm_decizii_code on public.sm_decizii(code);

create table if not exists public.sm_publicat (
  code text not null references public.sm_games(code) on delete cascade,
  team int not null check (team between 1 and 30),
  payload jsonb not null,
  updated_at timestamptz not null default now(),
  primary key (code, team)
);

alter table public.sm_games enable row level security;
alter table public.sm_decizii enable row level security;
alter table public.sm_publicat enable row level security;

-- studenții pot doar trimite decizii; nimeni nu poate citi direct tabelele
drop policy if exists sm_decizii_insert on public.sm_decizii;
create policy sm_decizii_insert on public.sm_decizii for insert to anon, authenticated with check (true);
grant insert on public.sm_decizii to anon, authenticated;

create or replace function public.sm_hash(p text) returns text
language sql immutable as $$ select encode(sha256(convert_to(p, 'UTF8')), 'hex') $$;

-- profesorul revendică un cod de joc (prima dată) sau verifică parola jocului
create or replace function public.sm_claim(p_code text, p_secret text) returns boolean
language plpgsql security definer set search_path = public as $$
declare h text;
begin
  if length(p_secret) < 16 then return false; end if;
  select secret_hash into h from sm_games where code = p_code;
  if h is null then
    insert into sm_games(code, secret_hash) values (p_code, sm_hash(p_secret));
    return true;
  end if;
  return h = sm_hash(p_secret);
end $$;

-- profesorul publică pentru fiecare echipă situația ei (rezultate, luna deschisă etc.)
create or replace function public.sm_publish(p_code text, p_secret text, p_team int, p_payload jsonb) returns boolean
language plpgsql security definer set search_path = public as $$
begin
  if not exists (select 1 from sm_games where code = p_code and secret_hash = sm_hash(p_secret)) then return false; end if;
  if pg_column_size(p_payload) > 200000 then return false; end if;
  insert into sm_publicat(code, team, payload, updated_at) values (p_code, p_team, p_payload, now())
  on conflict (code, team) do update set payload = excluded.payload, updated_at = now();
  return true;
end $$;

-- profesorul citește deciziile primite
create or replace function public.sm_decizii_joc(p_code text, p_secret text)
returns table (team int, luna int, token text, name text, d jsonb, created_at timestamptz)
language sql security definer set search_path = public as $$
  select x.team, x.luna, x.token, x.name, x.d, x.created_at from sm_decizii x
  where x.code = p_code and exists (select 1 from sm_games g where g.code = p_code and g.secret_hash = sm_hash(p_secret))
  order by x.created_at
$$;

-- echipa își citește situația (doar cu jetonul din codul QR al firmei)
create or replace function public.sm_echipa(p_code text, p_team int, p_token text) returns jsonb
language sql security definer set search_path = public as $$
  select payload from sm_publicat where code = p_code and team = p_team and payload->>'token' = p_token
$$;

-- profesorul șterge jocul de pe server (după arhivare)
create or replace function public.sm_sterge(p_code text, p_secret text) returns boolean
language plpgsql security definer set search_path = public as $$
begin
  delete from sm_games where code = p_code and secret_hash = sm_hash(p_secret);
  return found;
end $$;

revoke all on function public.sm_claim(text, text) from public;
revoke all on function public.sm_publish(text, text, int, jsonb) from public;
revoke all on function public.sm_decizii_joc(text, text) from public;
revoke all on function public.sm_echipa(text, int, text) from public;
revoke all on function public.sm_sterge(text, text) from public;
grant execute on function public.sm_claim(text, text) to anon, authenticated;
grant execute on function public.sm_publish(text, text, int, jsonb) to anon, authenticated;
grant execute on function public.sm_decizii_joc(text, text) to anon, authenticated;
grant execute on function public.sm_echipa(text, int, text) to anon, authenticated;
grant execute on function public.sm_sterge(text, text) to anon, authenticated;
