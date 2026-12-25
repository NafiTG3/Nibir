-- =====================================================================
-- Complete backend schema. Paste into Supabase SQL Editor and press Run.
-- Safe to run on an empty project AND to run again later (idempotent).
--
-- Before you run it, in the Supabase dashboard:
--   Authentication -> Providers -> Email -> turn OFF "Confirm email"
--   Leave Google and every other provider disabled.
-- =====================================================================

-- ---------------------------------------------------------------- profiles
create table if not exists public.profiles (
  id          bigint generated always as identity (start with 100000) primary key,
  auth_id     uuid   not null unique references auth.users(id) on delete cascade,
  phone       text   not null unique,
  first_name  text   not null default '',
  last_name   text   not null default '',
  username    text   unique,
  created_at  timestamptz not null default now()
);

alter table public.profiles drop constraint if exists profiles_username_format;
alter table public.profiles add constraint profiles_username_format
  check (username is null or username ~ '^[a-z][a-z0-9_]{4,31}$');

-- Profile id of the signed-in user (this numeric id is the user id inside the app).
create or replace function public.my_profile_id()
returns bigint language sql stable security definer set search_path = public as $$
  select id from public.profiles where auth_id = auth.uid()
$$;
revoke all on function public.my_profile_id() from public;
grant execute on function public.my_profile_id() to authenticated;

-- Create the profile automatically on signup. The phone number comes from the internal
-- email (<phone>@users.nibir.app), never from user-supplied metadata.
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

-- ---------------------------------------------------------------- groups, supergroups, channels
create table if not exists public.chats (
  id          bigint generated always as identity (start with 1000) primary key,
  kind        text   not null check (kind in ('group', 'supergroup', 'channel')),
  title       text   not null check (char_length(title) between 1 and 128),
  about       text   not null default '',
  username    text   unique check (username is null or username ~ '^[a-z][a-z0-9_]{4,31}$'),
  creator_id  bigint not null references public.profiles(id) on delete cascade,
  created_at  timestamptz not null default now()
);

create table if not exists public.chat_members (
  chat_id     bigint not null references public.chats(id) on delete cascade,
  user_id     bigint not null references public.profiles(id) on delete cascade,
  role        text   not null default 'member' check (role in ('creator', 'member')),
  inviter_id  bigint references public.profiles(id) on delete set null,
  joined_at   timestamptz not null default now(),
  primary key (chat_id, user_id)
);
create index if not exists chat_members_user_idx on public.chat_members (user_id);

create table if not exists public.chat_read_state (
  owner              bigint not null references public.profiles(id) on delete cascade,
  chat_id            bigint not null references public.chats(id) on delete cascade,
  read_inbox_max_id  int    not null default 0,
  primary key (owner, chat_id)
);

-- Privacy rules per user and setting (last seen, phone number, ...). Stored as a JSON list of rules.
create table if not exists public.privacy_settings (
  owner       bigint not null references public.profiles(id) on delete cascade,
  key         text   not null,
  rules       jsonb  not null default '[]',
  updated_at  timestamptz not null default now(),
  primary key (owner, key)
);

create table if not exists public.chat_invites (
  code        text   primary key,
  chat_id     bigint not null references public.chats(id) on delete cascade,
  creator_id  bigint not null references public.profiles(id) on delete cascade,
  revoked     boolean not null default false,
  created_at  timestamptz not null default now()
);
create index if not exists chat_invites_chat_idx on public.chat_invites (chat_id);

-- ---------------------------------------------------------------- messages
-- A message goes either to one user (receiver_id) or to a chat (chat_id), never both.
create table if not exists public.messages (
  id           int generated always as identity primary key,   -- used directly as the message id in the app
  sender_id    bigint not null references public.profiles(id) on delete cascade,
  receiver_id  bigint references public.profiles(id) on delete cascade,
  chat_id      bigint references public.chats(id) on delete cascade,
  action       text,
  text         text   not null check (char_length(text) between 1 and 4096),
  created_at   timestamptz not null default now()
);
-- Upgrade path for projects that already ran the older numbered scripts.
alter table public.messages alter column receiver_id drop not null;
alter table public.messages add column if not exists chat_id bigint references public.chats(id) on delete cascade;
alter table public.messages add column if not exists action  text;
alter table public.messages drop constraint if exists messages_target_check;
alter table public.messages add constraint messages_target_check
  check ((receiver_id is null) <> (chat_id is null));
create index if not exists messages_sender_idx   on public.messages (sender_id, id);
create index if not exists messages_receiver_idx on public.messages (receiver_id, id);
create index if not exists messages_chat_idx     on public.messages (chat_id, id);

-- Every insert and every edit gets a new, increasing version. The app syncs by version,
-- so edits reach other people's phones too. created_version never changes.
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

-- How far each user has read each 1:1 conversation (unread counts and read ticks).
create table if not exists public.read_state (
  owner              bigint not null references public.profiles(id) on delete cascade,
  peer               bigint not null references public.profiles(id) on delete cascade,
  read_inbox_max_id  int    not null default 0,
  primary key (owner, peer)
);

-- ---------------------------------------------------------------- helpers
-- security definer, so policies never recurse into themselves
create or replace function public.my_chat_ids()
returns setof bigint language sql stable security definer set search_path = public as $$
  select chat_id from public.chat_members where user_id = public.my_profile_id()
$$;
revoke all on function public.my_chat_ids() from public;
grant execute on function public.my_chat_ids() to authenticated;

-- Members may post in groups and supergroups; only the creator may post in a channel.
create or replace function public.can_post_in_chat(cid bigint)
returns boolean language sql stable security definer set search_path = public as $$
  select exists (
    select 1 from public.chat_members m join public.chats c on c.id = m.chat_id
    where m.chat_id = cid and m.user_id = public.my_profile_id()
      and (c.kind <> 'channel' or m.role = 'creator')
  )
$$;
revoke all on function public.can_post_in_chat(bigint) from public;
grant execute on function public.can_post_in_chat(bigint) to authenticated;

-- ---------------------------------------------------------------- row level security
alter table public.profiles        enable row level security;
alter table public.chats           enable row level security;
alter table public.chat_members    enable row level security;
alter table public.chat_read_state enable row level security;
alter table public.messages        enable row level security;
alter table public.read_state      enable row level security;
alter table public.chat_invites    enable row level security;
alter table public.privacy_settings enable row level security;

-- profiles: any signed-in user can read (needed for search); nobody edits the phone
drop policy if exists profiles_select on public.profiles;
create policy profiles_select on public.profiles for select to authenticated using (true);

drop policy if exists profiles_update_own on public.profiles;
create policy profiles_update_own on public.profiles for update to authenticated
  using (auth_id = auth.uid()) with check (auth_id = auth.uid());

-- chats and members: visible only to members
drop policy if exists chats_select on public.chats;
create policy chats_select on public.chats for select to authenticated
  using (id in (select public.my_chat_ids()));

drop policy if exists chat_members_select on public.chat_members;
create policy chat_members_select on public.chat_members for select to authenticated
  using (chat_id in (select public.my_chat_ids()));

drop policy if exists privacy_select on public.privacy_settings;
create policy privacy_select on public.privacy_settings for select to authenticated
  using (owner = public.my_profile_id());
drop policy if exists privacy_insert on public.privacy_settings;
create policy privacy_insert on public.privacy_settings for insert to authenticated
  with check (owner = public.my_profile_id());
drop policy if exists privacy_update on public.privacy_settings;
create policy privacy_update on public.privacy_settings for update to authenticated
  using (owner = public.my_profile_id()) with check (owner = public.my_profile_id());

drop policy if exists chat_invites_select on public.chat_invites;
create policy chat_invites_select on public.chat_invites for select to authenticated
  using (chat_id in (select public.my_chat_ids()));

-- messages: read your own 1:1 messages and the messages of your chats; write only as yourself
drop policy if exists messages_select on public.messages;
create policy messages_select on public.messages for select to authenticated
  using (
    sender_id = public.my_profile_id()
    or receiver_id = public.my_profile_id()
    or chat_id in (select public.my_chat_ids())
  );

drop policy if exists messages_insert on public.messages;
create policy messages_insert on public.messages for insert to authenticated
  with check (
    sender_id = public.my_profile_id()
    and action is null
    and (
      (chat_id is null and receiver_id is not null)
      or (chat_id is not null and receiver_id is null and public.can_post_in_chat(chat_id))
    )
  );
-- No update or delete policies: messages are immutable for now.

-- read state
drop policy if exists read_state_select on public.read_state;
create policy read_state_select on public.read_state for select to authenticated
  using (owner = public.my_profile_id() or peer = public.my_profile_id());
drop policy if exists read_state_insert on public.read_state;
create policy read_state_insert on public.read_state for insert to authenticated
  with check (owner = public.my_profile_id());
drop policy if exists read_state_update on public.read_state;
create policy read_state_update on public.read_state for update to authenticated
  using (owner = public.my_profile_id()) with check (owner = public.my_profile_id());

drop policy if exists chat_read_select on public.chat_read_state;
create policy chat_read_select on public.chat_read_state for select to authenticated
  using (owner = public.my_profile_id());
drop policy if exists chat_read_insert on public.chat_read_state;
create policy chat_read_insert on public.chat_read_state for insert to authenticated
  with check (owner = public.my_profile_id());
drop policy if exists chat_read_update on public.chat_read_state;
create policy chat_read_update on public.chat_read_state for update to authenticated
  using (owner = public.my_profile_id()) with check (owner = public.my_profile_id());

-- ---------------------------------------------------------------- table privileges
grant usage on schema public to authenticated;
revoke all on public.profiles, public.chats, public.chat_members, public.chat_read_state,
              public.messages, public.read_state, public.chat_invites, public.privacy_settings from anon, authenticated;
grant select on public.profiles, public.chats, public.chat_members, public.chat_invites to authenticated;
grant update (first_name, last_name, username) on public.profiles to authenticated;
grant select, insert on public.messages to authenticated;
grant select, insert, update on public.read_state, public.chat_read_state, public.privacy_settings to authenticated;

-- ---------------------------------------------------------------- functions the app calls
-- Set or clear the username (empty text clears it).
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
  if u is not null and exists (select 1 from public.chats where username = u) then
    raise exception 'USERNAME_OCCUPIED' using errcode = '23505';
  end if;
  update public.profiles set username = u where id = me returning * into res;
  return res;
exception when unique_violation then
  raise exception 'USERNAME_OCCUPIED' using errcode = '23505';
end $$;
revoke all on function public.set_username(text) from public;
grant execute on function public.set_username(text) to authenticated;

-- Create a group / supergroup / channel together with its first (service) message.
create or replace function public.create_chat(p_kind text, p_title text, p_about text, p_members bigint[])
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  me  bigint := public.my_profile_id();
  t   text   := left(trim(coalesce(p_title, '')), 128);
  cid bigint;
  mid int;
begin
  if me is null then raise exception 'NOT_SIGNED_IN' using errcode = '28000'; end if;
  if p_kind not in ('group', 'supergroup', 'channel') then raise exception 'CHAT_KIND_INVALID' using errcode = '22023'; end if;
  if t = '' then raise exception 'CHAT_TITLE_EMPTY' using errcode = '22023'; end if;

  insert into public.chats (kind, title, about, creator_id)
    values (p_kind, t, left(coalesce(p_about, ''), 255), me) returning id into cid;
  insert into public.chat_members (chat_id, user_id, role, inviter_id) values (cid, me, 'creator', me);
  insert into public.chat_members (chat_id, user_id, role, inviter_id)
    select cid, p.id, 'member', me from public.profiles p
    where p.id = any (coalesce(p_members, '{}')) and p.id <> me
    on conflict do nothing;
  insert into public.messages (sender_id, chat_id, text, action) values (me, cid, t, 'create') returning id into mid;
  return jsonb_build_object('chat_id', cid, 'message_id', mid);
end $$;
revoke all on function public.create_chat(text, text, text, bigint[]) from public;
grant execute on function public.create_chat(text, text, text, bigint[]) to authenticated;

-- Add members: any member for groups and supergroups, only the creator for channels.
create or replace function public.add_chat_members(p_chat bigint, p_members bigint[])
returns void language plpgsql security definer set search_path = public as $$
declare
  me bigint := public.my_profile_id();
  k  text;
  r  text;
begin
  select c.kind, m.role into k, r from public.chats c
    join public.chat_members m on m.chat_id = c.id and m.user_id = me where c.id = p_chat;
  if k is null then raise exception 'CHAT_ID_INVALID' using errcode = '22023'; end if;
  if k = 'channel' and r <> 'creator' then raise exception 'CHAT_ADMIN_REQUIRED' using errcode = '42501'; end if;
  with ins as (
    insert into public.chat_members (chat_id, user_id, role, inviter_id)
      select p_chat, p.id, 'member', me from public.profiles p
      where p.id = any (coalesce(p_members, '{}'))
      on conflict do nothing
      returning user_id
  )
  insert into public.messages (sender_id, chat_id, text, action)
    select me, p_chat, ins.user_id::text, 'add' from ins;
end $$;
revoke all on function public.add_chat_members(bigint, bigint[]) from public;
grant execute on function public.add_chat_members(bigint, bigint[]) to authenticated;

-- Usernames share one name space across people, groups and channels.
-- p_for_chat = null: checking a name for my own profile; otherwise for that chat.
create or replace function public.username_available(p_name text, p_for_chat bigint default null)
returns boolean language sql stable security definer set search_path = public as $$
  select not exists (
           select 1 from public.profiles
           where username = lower(p_name)
             and (p_for_chat is not null or id <> coalesce(public.my_profile_id(), 0)))
     and not exists (
           select 1 from public.chats
           where username = lower(p_name)
             and (p_for_chat is null or id <> p_for_chat))
$$;
revoke all on function public.username_available(text, bigint) from public;
grant execute on function public.username_available(text, bigint) to authenticated;

-- Public username for a supergroup or channel (empty text makes it private again). Creator only.
create or replace function public.set_chat_username(p_chat bigint, p_username text)
returns public.chats language plpgsql security definer set search_path = public as $$
declare
  me  bigint := public.my_profile_id();
  u   text   := lower(nullif(trim(coalesce(p_username, '')), ''));
  c   public.chats;
begin
  if me is null then raise exception 'NOT_SIGNED_IN' using errcode = '28000'; end if;
  select * into c from public.chats where id = p_chat;
  if not found or c.creator_id <> me then raise exception 'CHAT_ADMIN_REQUIRED' using errcode = '42501'; end if;
  if c.kind = 'group' then raise exception 'CHANNEL_INVALID' using errcode = '22023'; end if;
  if u is not null and u !~ '^[a-z][a-z0-9_]{4,31}$' then raise exception 'USERNAME_INVALID' using errcode = '22023'; end if;
  if u is not null and not public.username_available(u, p_chat) then
    raise exception 'USERNAME_OCCUPIED' using errcode = '23505';
  end if;
  update public.chats set username = u where id = p_chat returning * into c;
  return c;
exception when unique_violation then
  raise exception 'USERNAME_OCCUPIED' using errcode = '23505';
end $$;
revoke all on function public.set_chat_username(bigint, text) from public;
grant execute on function public.set_chat_username(bigint, text) to authenticated;

-- Invite links (private groups and channels). Anyone who has the code can look it up and join.
create or replace function public.create_chat_invite(p_chat bigint)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  me bigint := public.my_profile_id();
  k  text;
  r  text;
  c  text;
begin
  select ch.kind, m.role into k, r from public.chats ch
    join public.chat_members m on m.chat_id = ch.id and m.user_id = me where ch.id = p_chat;
  if k is null then raise exception 'CHAT_ID_INVALID' using errcode = '22023'; end if;
  if k = 'channel' and r <> 'creator' then raise exception 'CHAT_ADMIN_REQUIRED' using errcode = '42501'; end if;
  select i.code into c from public.chat_invites i where i.chat_id = p_chat and not i.revoked order by i.created_at desc limit 1;
  if c is null then
    c := left(replace(gen_random_uuid()::text || gen_random_uuid()::text, '-', ''), 22);
    insert into public.chat_invites (code, chat_id, creator_id) values (c, p_chat, me);
  end if;
  return jsonb_build_object('code', c);
end $$;
revoke all on function public.create_chat_invite(bigint) from public;
grant execute on function public.create_chat_invite(bigint) to authenticated;

create or replace function public.check_chat_invite(p_code text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  me  bigint := public.my_profile_id();
  cid bigint;
  c   public.chats;
  n   int;
begin
  if me is null then raise exception 'NOT_SIGNED_IN' using errcode = '28000'; end if;
  select i.chat_id into cid from public.chat_invites i where i.code = p_code and not i.revoked;
  if cid is null then raise exception 'INVITE_HASH_INVALID' using errcode = '22023'; end if;
  select * into c from public.chats where id = cid;
  select count(*) into n from public.chat_members where chat_id = cid;
  return jsonb_build_object(
    'chat_id', c.id, 'kind', c.kind, 'title', c.title, 'about', c.about, 'members', n,
    'already_member', exists (select 1 from public.chat_members where chat_id = cid and user_id = me));
end $$;
revoke all on function public.check_chat_invite(text) from public;
grant execute on function public.check_chat_invite(text) to authenticated;

create or replace function public.join_chat_by_invite(p_code text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  me  bigint := public.my_profile_id();
  cid bigint;
  inv bigint;
begin
  if me is null then raise exception 'NOT_SIGNED_IN' using errcode = '28000'; end if;
  select i.chat_id, i.creator_id into cid, inv from public.chat_invites i where i.code = p_code and not i.revoked;
  if cid is null then raise exception 'INVITE_HASH_INVALID' using errcode = '22023'; end if;
  with ins as (
    insert into public.chat_members (chat_id, user_id, role, inviter_id) values (cid, me, 'member', inv)
      on conflict do nothing returning user_id
  )
  insert into public.messages (sender_id, chat_id, text, action) select me, cid, 'joined', 'join' from ins;
  return jsonb_build_object('chat_id', cid);
end $$;
revoke all on function public.join_chat_by_invite(text) from public;
grant execute on function public.join_chat_by_invite(text) to authenticated;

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
