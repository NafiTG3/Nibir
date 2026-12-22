-- Groups, supergroups and channels. Run after 001, 002 and 003.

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

-- Messages can now belong to a chat instead of a single receiver.
alter table public.messages alter column receiver_id drop not null;
alter table public.messages add column if not exists chat_id bigint references public.chats(id) on delete cascade;
alter table public.messages add column if not exists action  text;
alter table public.messages drop constraint if exists messages_target_check;
alter table public.messages add constraint messages_target_check
  check ((receiver_id is null) <> (chat_id is null));
create index if not exists messages_chat_idx on public.messages (chat_id, id);

-- Helpers (security definer, so policies never recurse into themselves).
create or replace function public.my_chat_ids()
returns setof bigint language sql stable security definer set search_path = public as $$
  select chat_id from public.chat_members where user_id = public.my_profile_id()
$$;
revoke all on function public.my_chat_ids() from public;
grant execute on function public.my_chat_ids() to authenticated;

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

-- Row level security
alter table public.chats           enable row level security;
alter table public.chat_members    enable row level security;
alter table public.chat_read_state enable row level security;

drop policy if exists chats_select on public.chats;
create policy chats_select on public.chats for select to authenticated
  using (id in (select public.my_chat_ids()));

drop policy if exists chat_members_select on public.chat_members;
create policy chat_members_select on public.chat_members for select to authenticated
  using (chat_id in (select public.my_chat_ids()));

drop policy if exists chat_read_select on public.chat_read_state;
create policy chat_read_select on public.chat_read_state for select to authenticated
  using (owner = public.my_profile_id());
drop policy if exists chat_read_insert on public.chat_read_state;
create policy chat_read_insert on public.chat_read_state for insert to authenticated
  with check (owner = public.my_profile_id());
drop policy if exists chat_read_update on public.chat_read_state;
create policy chat_read_update on public.chat_read_state for update to authenticated
  using (owner = public.my_profile_id()) with check (owner = public.my_profile_id());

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

-- Create a group / supergroup / channel with its first (service) message.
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

-- Add members: any member for groups/supergroups, only the creator for channels.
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
  insert into public.chat_members (chat_id, user_id, role, inviter_id)
    select p_chat, p.id, 'member', me from public.profiles p
    where p.id = any (coalesce(p_members, '{}'))
    on conflict do nothing;
end $$;
revoke all on function public.add_chat_members(bigint, bigint[]) from public;
grant execute on function public.add_chat_members(bigint, bigint[]) to authenticated;
