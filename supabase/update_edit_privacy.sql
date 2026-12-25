-- Update: message editing (edits sync to everyone) and saved privacy settings.
-- Run once on top of the schema you already installed. Safe to run again.

create sequence if not exists public.message_version_seq;
alter table public.messages add column if not exists edited_at       timestamptz;
alter table public.messages add column if not exists version         int;
alter table public.messages add column if not exists created_version int;
update public.messages set version = id where version is null;
update public.messages set created_version = version where created_version is null;
do $$
begin
  perform setval('public.message_version_seq',
    greatest((select coalesce(max(version), 0) from public.messages),
             (select last_value from public.message_version_seq), 1));
end $$;
create index if not exists messages_version_idx on public.messages (version);

create or replace function public.messages_set_version()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  new.version := nextval('public.message_version_seq');
  if tg_op = 'INSERT' then
    new.created_version := new.version;
  end if;
  return new;
end $$;
drop trigger if exists messages_version on public.messages;
create trigger messages_version before insert or update on public.messages
  for each row execute function public.messages_set_version();

create table if not exists public.privacy_settings (
  owner       bigint not null references public.profiles(id) on delete cascade,
  key         text   not null,
  rules       jsonb  not null default '[]',
  updated_at  timestamptz not null default now(),
  primary key (owner, key)
);
alter table public.privacy_settings enable row level security;
drop policy if exists privacy_select on public.privacy_settings;
create policy privacy_select on public.privacy_settings for select to authenticated
  using (owner = public.my_profile_id());
drop policy if exists privacy_insert on public.privacy_settings;
create policy privacy_insert on public.privacy_settings for insert to authenticated
  with check (owner = public.my_profile_id());
drop policy if exists privacy_update on public.privacy_settings;
create policy privacy_update on public.privacy_settings for update to authenticated
  using (owner = public.my_profile_id()) with check (owner = public.my_profile_id());
revoke all on public.privacy_settings from anon, authenticated;
grant select, insert, update on public.privacy_settings to authenticated;

-- Edit the text of one of my own messages.
create or replace function public.edit_message(p_id int, p_text text)
returns public.messages language plpgsql security definer set search_path = public as $$
declare
  me bigint := public.my_profile_id();
  t  text   := trim(coalesce(p_text, ''));
  m  public.messages;
begin
  if me is null then raise exception 'NOT_SIGNED_IN' using errcode = '28000'; end if;
  if t = '' then raise exception 'MESSAGE_EMPTY' using errcode = '22023'; end if;
  if char_length(t) > 4096 then raise exception 'MESSAGE_TOO_LONG' using errcode = '22023'; end if;
  select * into m from public.messages where id = p_id and sender_id = me and action is null;
  if not found then raise exception 'MESSAGE_ID_INVALID' using errcode = '22023'; end if;
  if m.text = t then raise exception 'MESSAGE_NOT_MODIFIED' using errcode = '22023'; end if;
  update public.messages set text = t, edited_at = now() where id = p_id returning * into m;
  return m;
end $$;
revoke all on function public.edit_message(int, text) from public;
grant execute on function public.edit_message(int, text) to authenticated;
