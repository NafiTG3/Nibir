-- Run this once in Supabase: SQL Editor -> New query -> paste -> Run.
-- Also in Dashboard: Authentication -> Providers -> Email -> turn OFF "Confirm email".
-- Leave Google and every other provider disabled.

create table if not exists public.profiles (
  id          bigint generated always as identity (start with 100000) primary key,
  auth_id     uuid not null unique references auth.users(id) on delete cascade,
  phone       text not null unique,
  first_name  text not null default '',
  last_name   text not null default '',
  username    text unique,
  created_at  timestamptz not null default now()
);

alter table public.profiles enable row level security;

-- Any signed-in user can read profiles (needed later for contacts and chat lists).
drop policy if exists profiles_select on public.profiles;
create policy profiles_select on public.profiles
  for select to authenticated using (true);

-- A user can only edit their own row, and only these columns (never the phone).
drop policy if exists profiles_update_own on public.profiles;
create policy profiles_update_own on public.profiles
  for update to authenticated
  using (auth_id = auth.uid()) with check (auth_id = auth.uid());
revoke update on public.profiles from authenticated;
grant update (first_name, last_name, username) on public.profiles to authenticated;

-- Create the profile automatically on signup.
-- The phone is taken from the internal email (<phone>@users.nibir.app), not from
-- user-supplied metadata, so nobody can register a profile with someone else's number.
create or replace function public.handle_new_user()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  insert into public.profiles (auth_id, phone, first_name, last_name)
  values (
    new.id,
    split_part(new.email, '@', 1),
    left(coalesce(new.raw_user_meta_data->>'first_name', ''), 64),
    left(coalesce(new.raw_user_meta_data->>'last_name', ''), 64)
  );
  return new;
end $$;

drop trigger if exists on_auth_user_created on auth.users;
create trigger on_auth_user_created
  after insert on auth.users
  for each row execute function public.handle_new_user();
