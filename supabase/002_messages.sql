-- Phase 2: 1:1 text messages and read state.
-- Run after 001_init.sql (SQL Editor -> New query -> paste -> Run).

-- Profile id of the signed-in user (profiles.id is the numeric user id used by the app).
create or replace function public.my_profile_id()
returns bigint language sql stable security definer set search_path = public as $$
  select id from public.profiles where auth_id = auth.uid()
$$;
revoke all on function public.my_profile_id() from public;
grant execute on function public.my_profile_id() to authenticated;

create table if not exists public.messages (
  id           int generated always as identity primary key,   -- used directly as the message id in the app
  sender_id    bigint not null references public.profiles(id) on delete cascade,
  receiver_id  bigint not null references public.profiles(id) on delete cascade,
  text         text   not null check (char_length(text) between 1 and 4096),
  created_at   timestamptz not null default now()
);
create index if not exists messages_sender_idx   on public.messages (sender_id, id);
create index if not exists messages_receiver_idx on public.messages (receiver_id, id);

alter table public.messages enable row level security;

drop policy if exists messages_select on public.messages;
create policy messages_select on public.messages
  for select to authenticated
  using (sender_id = public.my_profile_id() or receiver_id = public.my_profile_id());

drop policy if exists messages_insert on public.messages;
create policy messages_insert on public.messages
  for insert to authenticated
  with check (sender_id = public.my_profile_id());
-- No update or delete policies yet: messages are immutable in this phase.

-- How far each user has read each conversation (drives unread counts and read ticks).
create table if not exists public.read_state (
  owner              bigint not null references public.profiles(id) on delete cascade,
  peer               bigint not null references public.profiles(id) on delete cascade,
  read_inbox_max_id  int    not null default 0,
  primary key (owner, peer)
);
alter table public.read_state enable row level security;

drop policy if exists read_state_select on public.read_state;
create policy read_state_select on public.read_state
  for select to authenticated
  using (owner = public.my_profile_id() or peer = public.my_profile_id());

drop policy if exists read_state_insert on public.read_state;
create policy read_state_insert on public.read_state
  for insert to authenticated with check (owner = public.my_profile_id());

drop policy if exists read_state_update on public.read_state;
create policy read_state_update on public.read_state
  for update to authenticated
  using (owner = public.my_profile_id()) with check (owner = public.my_profile_id());
