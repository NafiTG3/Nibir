-- Update: invite links, channel/group usernames, "added to group" messages.
-- Run this once on top of the schema you already installed. Safe to run again.

create table if not exists public.chat_invites (
  code        text   primary key,
  chat_id     bigint not null references public.chats(id) on delete cascade,
  creator_id  bigint not null references public.profiles(id) on delete cascade,
  revoked     boolean not null default false,
  created_at  timestamptz not null default now()
);
create index if not exists chat_invites_chat_idx on public.chat_invites (chat_id);
alter table public.chat_invites enable row level security;
drop policy if exists chat_invites_select on public.chat_invites;
create policy chat_invites_select on public.chat_invites for select to authenticated
  using (chat_id in (select public.my_chat_ids()));
revoke all on public.chat_invites from anon, authenticated;
grant select on public.chat_invites to authenticated;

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
