-- Usernames: format check + a safe function the app calls to set or clear a username.
-- Run in Supabase SQL Editor after 001 and 002.

alter table public.profiles drop constraint if exists profiles_username_format;
alter table public.profiles add constraint profiles_username_format
  check (username is null or username ~ '^[a-z][a-z0-9_]{4,31}$');

create or replace function public.set_username(new_username text)
returns public.profiles
language plpgsql security definer set search_path = public as $$
declare
  me  bigint := public.my_profile_id();
  u   text   := lower(nullif(trim(coalesce(new_username, '')), ''));
  res public.profiles;
begin
  if me is null then
    raise exception 'NOT_SIGNED_IN' using errcode = '28000';
  end if;
  if u is not null and u !~ '^[a-z][a-z0-9_]{4,31}$' then
    raise exception 'USERNAME_INVALID' using errcode = '22023';
  end if;
  update public.profiles set username = u where id = me returning * into res;
  return res;
exception when unique_violation then
  raise exception 'USERNAME_OCCUPIED' using errcode = '23505';
end $$;

revoke all on function public.set_username(text) from public;
grant execute on function public.set_username(text) to authenticated;
