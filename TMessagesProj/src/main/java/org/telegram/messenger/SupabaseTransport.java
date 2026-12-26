package org.telegram.messenger;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.RequestDelegateTimestamp;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_update;

import java.io.IOException;
import java.net.URLEncoder;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;


/**
 * Replaces Telegram's MTProto transport. ConnectionsManager hands every request to handle();
 * the supported ones are answered from Supabase with the same TL objects the UI already expects,
 * everything else gets a plain RPC error.
 * Scope: 1:1 text chats, groups, supergroups, channels, contacts, usernames.
 */
public class SupabaseTransport {

    private static final int MAX_ROWS = 1000;
    private static final int SEQ = 1;
    private static final String MSG_COLS = "id,sender_id,receiver_id,chat_id,action,text,created_at,edited_at,version,created_version";
    private static final String CHAT_COLS = "id,kind,title,about,username,creator_id,created_at";

    private static class RpcError extends Exception {
        final int code;

        RpcError(int code, String text) {
            super(text);
            this.code = code;
        }
    }

    /** A user (positive id) or a chat/channel (row of the chats table). */
    private static class Target {
        final boolean chat;
        final long id;

        Target(boolean chat, long id) {
            this.chat = chat;
            this.id = id;
        }
    }

    // ------------------------------------------------------------------ entry point

    /** Returns true when the request was taken over (always, while Telegram's network is disabled). */
    public static boolean handle(int account, TLObject req, RequestDelegate onComplete, RequestDelegateTimestamp onTimestamp) {
        if (SupabaseClient.TELEGRAM_NETWORK_ENABLED) {
            return false;
        }
        Utilities.globalQueue.postRunnable(() -> {
            TLObject response = null;
            TLRPC.TL_error error = null;
            final String name = req.getClass().getName().replace("org.telegram.tgnet.", "");
            final long startedAt = System.currentTimeMillis();
            SupabaseClient.useAccount(account);
            try {
                response = dispatch(account, req);
                AppLog.d("transport", name + " ok (" + (System.currentTimeMillis() - startedAt) + " ms)");
            } catch (RpcError e) {
                error = error(e.code, e.getMessage());
                if (e.code == 401) {
                    AppLog.once("transport", "401-" + account, "Account slot " + account + " has no server login (401 " + e.getMessage() + ")");
                } else if ("METHOD_NOT_SUPPORTED".equals(e.getMessage())) {
                    AppLog.once("unsupported", name, "Not supported by the server yet: " + name);
                } else {
                    AppLog.w("transport", name + " -> " + e.code + " " + e.getMessage());
                }
            } catch (SupabaseClient.ApiException e) {
                error = error(401, "SUPABASE_" + e.getMessage());
                AppLog.w("transport", name + " -> 401 " + e.getMessage());
            } catch (IOException e) {
                error = error(500, "NETWORK_ERROR");
                AppLog.e("transport", name + " -> network error: " + e, null);
            } catch (Exception e) {
                AppLog.e("transport", name + " -> INTERNAL_ERROR", e);
                FileLog.e(e);
                error = error(500, "INTERNAL_ERROR");
            } finally {
                SupabaseClient.clearAccount();
            }
            final TLObject resp = response;
            final TLRPC.TL_error err = error;
            Utilities.stageQueue.postRunnable(() -> {
                if (onComplete != null) {
                    onComplete.run(resp, err);
                } else if (onTimestamp != null) {
                    onTimestamp.run(resp, err, System.currentTimeMillis());
                }
            });
        });
        return true;
    }

    private static TLRPC.TL_error error(int code, String text) {
        TLRPC.TL_error e = new TLRPC.TL_error();
        e.code = code;
        e.text = text;
        return e;
    }

    private static TLObject dispatch(int account, TLObject req) throws Exception {
        long me = SupabaseClient.myId();
        if (me == 0) {
            throw new RpcError(401, "AUTH_KEY_UNREGISTERED");
        }
        if (req instanceof TLRPC.TL_messages_getDialogs) {
            return getDialogs(me, (TLRPC.TL_messages_getDialogs) req);
        } else if (req instanceof TLRPC.TL_messages_getHistory) {
            return getHistory(me, (TLRPC.TL_messages_getHistory) req);
        } else if (req instanceof TLRPC.TL_messages_sendMessage) {
            return sendMessage(me, (TLRPC.TL_messages_sendMessage) req);
        } else if (req instanceof TLRPC.TL_messages_readHistory) {
            TLRPC.TL_messages_readHistory r = (TLRPC.TL_messages_readHistory) req;
            return readHistory(account, me, target(r.peer, me), r.max_id);
        } else if (req instanceof TLRPC.TL_channels_readHistory) {
            TLRPC.TL_channels_readHistory r = (TLRPC.TL_channels_readHistory) req;
            markChatRead(me, r.channel.channel_id, r.max_id);
            return new TLRPC.TL_boolTrue();
        } else if (req instanceof TLRPC.TL_updates_getState) {
            return getState();
        } else if (req instanceof TLRPC.TL_updates_getDifference) {
            return getDifference(me, (TLRPC.TL_updates_getDifference) req);
        } else if (req instanceof TLRPC.TL_contacts_search) {
            return search(me, (TLRPC.TL_contacts_search) req);
        } else if (req instanceof TLRPC.TL_contacts_getContacts) {
            return getContacts(me);
        } else if (req instanceof TL_account.checkUsername) {
            return checkUsername(me, ((TL_account.checkUsername) req).username);
        } else if (req instanceof TL_account.updateUsername) {
            return updateUsername(((TL_account.updateUsername) req).username);
        } else if (req instanceof TLRPC.TL_messages_editMessage) {
            return editMessage(me, (TLRPC.TL_messages_editMessage) req);
        } else if (req instanceof TL_account.getPrivacy) {
            return getPrivacy(me, ((TL_account.getPrivacy) req).key);
        } else if (req instanceof TL_account.setPrivacy) {
            return setPrivacy(me, (TL_account.setPrivacy) req);
        } else if (req instanceof TLRPC.TL_channels_getAdminedPublicChannels) {
            TLRPC.TL_messages_chats none = new TLRPC.TL_messages_chats();
            none.chats = new ArrayList<>();
            none.count = 0;
            return none;
        } else if (req instanceof TLRPC.TL_channels_checkUsername) {
            TLRPC.TL_channels_checkUsername r = (TLRPC.TL_channels_checkUsername) req;
            return usernameAvailable(r.username, r.channel.channel_id);
        } else if (req instanceof TLRPC.TL_channels_updateUsername) {
            TLRPC.TL_channels_updateUsername r = (TLRPC.TL_channels_updateUsername) req;
            return updateChatUsername(r.channel.channel_id, r.username);
        } else if (req instanceof TLRPC.TL_messages_exportChatInvite) {
            return exportInvite(me, target(((TLRPC.TL_messages_exportChatInvite) req).peer, me));
        } else if (req instanceof TLRPC.TL_messages_getExportedChatInvites) {
            TLRPC.TL_messages_getExportedChatInvites r = (TLRPC.TL_messages_getExportedChatInvites) req;
            return listInvites(me, target(r.peer, me), r.revoked);
        } else if (req instanceof TLRPC.TL_messages_checkChatInvite) {
            return checkInvite(me, ((TLRPC.TL_messages_checkChatInvite) req).hash);
        } else if (req instanceof TLRPC.TL_messages_importChatInvite) {
            return importInvite(me, ((TLRPC.TL_messages_importChatInvite) req).hash);
        } else if (req instanceof TLRPC.TL_messages_createChat) {
            TLRPC.TL_messages_createChat r = (TLRPC.TL_messages_createChat) req;
            return invited(createChatCommon(me, "group", r.title, "", inputUserIds(r.users, me)));
        } else if (req instanceof TLRPC.TL_channels_createChannel) {
            TLRPC.TL_channels_createChannel r = (TLRPC.TL_channels_createChannel) req;
            return createChatCommon(me, r.broadcast ? "channel" : "supergroup", r.title, r.about, new ArrayList<Long>());
        } else if (req instanceof TLRPC.TL_messages_getFullChat) {
            return getFullChat(me, ((TLRPC.TL_messages_getFullChat) req).chat_id);
        } else if (req instanceof TLRPC.TL_channels_getFullChannel) {
            return getFullChat(me, ((TLRPC.TL_channels_getFullChannel) req).channel.channel_id);
        } else if (req instanceof TLRPC.TL_channels_getParticipants) {
            return getChannelParticipants(me, (TLRPC.TL_channels_getParticipants) req);
        } else if (req instanceof TLRPC.TL_messages_getChats) {
            return getChats(me, ((TLRPC.TL_messages_getChats) req).id);
        } else if (req instanceof TLRPC.TL_channels_getChannels) {
            ArrayList<Long> ids = new ArrayList<>();
            for (TLRPC.InputChannel c : ((TLRPC.TL_channels_getChannels) req).id) {
                ids.add(c.channel_id);
            }
            return getChats(me, ids);
        } else if (req instanceof TLRPC.TL_messages_addChatUser) {
            TLRPC.TL_messages_addChatUser r = (TLRPC.TL_messages_addChatUser) req;
            ArrayList<TLRPC.InputUser> one = new ArrayList<>();
            one.add(r.user_id);
            addMembers(r.chat_id, inputUserIds(one, me));
            return invited(emptyUpdates());
        } else if (req instanceof TLRPC.TL_channels_inviteToChannel) {
            TLRPC.TL_channels_inviteToChannel r = (TLRPC.TL_channels_inviteToChannel) req;
            addMembers(r.channel.channel_id, inputUserIds(r.users, me));
            return invited(emptyUpdates());
        }
        throw new RpcError(400, "METHOD_NOT_SUPPORTED");
    }

    // ------------------------------------------------------------------ chats and messages

    private static TLObject getDialogs(long me, TLRPC.TL_messages_getDialogs req) throws Exception {
        TLRPC.TL_messages_dialogs res = new TLRPC.TL_messages_dialogs();
        res.dialogs = new ArrayList<>();
        res.messages = new ArrayList<>();
        res.chats = new ArrayList<>();
        res.users = new ArrayList<>();
        // One page only: a request with an offset means "next page", which is empty.
        if (req.folder_id != 0 || req.offset_id != 0 || req.offset_date != 0) {
            return res;
        }

        // Row level security limits this to my 1:1 messages and the chats I am a member of.
        JSONArray rows = SupabaseClient.restArray("/rest/v1/messages?select=" + MSG_COLS + "&order=id.desc&limit=" + MAX_ROWS);

        LinkedHashMap<Long, JSONObject> lastByDialog = new LinkedHashMap<>();
        Set<Long> chatIds = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject m = rows.getJSONObject(i);
            long key = isChatRow(m) ? -m.getLong("chat_id") : peerOf(m, me);
            if (!lastByDialog.containsKey(key)) {
                lastByDialog.put(key, m);
            }
            if (isChatRow(m)) {
                chatIds.add(m.getLong("chat_id"));
            }
        }
        if (lastByDialog.isEmpty()) {
            return res;
        }

        Map<Long, Integer> readInbox = new HashMap<>();
        Map<Long, Integer> readOutbox = new HashMap<>();
        loadReadState(me, readInbox, readOutbox);
        Map<Long, Integer> chatRead = loadChatReadState(me);
        Map<Long, JSONObject> chats = loadChats(chatIds);
        Map<Long, Integer> counts = memberCounts(chatIds);

        Map<Long, Integer> unread = new HashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject m = rows.getJSONObject(i);
            long sender = m.getLong("sender_id");
            if (sender == me && isChatRow(m)) {
                continue;
            }
            long key;
            Integer read;
            if (isChatRow(m)) {
                key = -m.getLong("chat_id");
                read = chatRead.get(m.getLong("chat_id"));
            } else if (m.getLong("receiver_id") == me && sender != me) {
                key = sender;
                read = readInbox.get(sender);
            } else {
                continue;
            }
            if (m.getInt("id") > (read == null ? 0 : read)) {
                Integer c = unread.get(key);
                unread.put(key, c == null ? 1 : c + 1);
            }
        }

        Set<Long> userIds = new HashSet<>();
        userIds.add(me);
        for (Map.Entry<Long, JSONObject> e : lastByDialog.entrySet()) {
            long key = e.getKey();
            JSONObject m = e.getValue();
            TLRPC.TL_dialog d = new TLRPC.TL_dialog();
            d.notify_settings = new TLRPC.TL_peerNotifySettings();
            if (isChatRow(m)) {
                long cid = m.getLong("chat_id");
                JSONObject c = chats.get(cid);
                if (c == null) {
                    continue;
                }
                String kind = c.getString("kind");
                Integer in = chatRead.get(cid);
                d.peer = chatPeer(kind, cid);
                d.read_inbox_max_id = in == null ? 0 : in;
                d.read_outbox_max_id = 0;
                res.chats.add(buildChat(c, me, counts));
                res.messages.add(buildMessage(m, me, d.read_inbox_max_id, 0, kind));
                collectUsers(m, userIds);
            } else {
                Integer in = readInbox.get(key);
                Integer out = readOutbox.get(key);
                d.peer = peerUser(key);
                d.read_inbox_max_id = in == null ? 0 : in;
                d.read_outbox_max_id = out == null ? 0 : out;
                res.messages.add(buildMessage(m, me, d.read_inbox_max_id, d.read_outbox_max_id, null));
                userIds.add(key);
            }
            d.top_message = m.getInt("id");
            Integer u = unread.get(key);
            d.unread_count = u == null ? 0 : u;
            res.dialogs.add(d);
        }
        res.users.addAll(loadUsers(userIds, me));
        return res;
    }

    private static TLObject getHistory(long me, TLRPC.TL_messages_getHistory req) throws Exception {
        Target t = target(req.peer, me);
        int limit = Math.max(1, Math.min(req.limit <= 0 ? 20 : req.limit, 100));

        String scope;
        if (t.chat) {
            scope = "chat_id=eq." + t.id;
        } else {
            scope = "or=(and(sender_id.eq." + me + ",receiver_id.eq." + t.id + "),and(sender_id.eq." + t.id + ",receiver_id.eq." + me + "))";
        }
        String filter = "";
        boolean ascending = false;
        if (req.min_id > 0) {
            filter += "&id=gt." + req.min_id;
            ascending = true;
        } else if (req.max_id > 0) {
            filter += "&id=lt." + req.max_id;
        } else if (req.offset_id > 0) {
            filter += "&id=lt." + req.offset_id;
        }
        JSONArray rows = SupabaseClient.restArray("/rest/v1/messages?select=" + MSG_COLS + "&" + scope
                + filter + "&order=id." + (ascending ? "asc" : "desc") + "&limit=" + limit);

        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        res.messages = new ArrayList<>();
        res.chats = new ArrayList<>();
        res.users = new ArrayList<>();
        ArrayList<TLRPC.Message> list = new ArrayList<>();
        Set<Long> ids = new HashSet<>();
        ids.add(me);

        if (t.chat) {
            JSONObject c = chatRow(t.id);
            String kind = c.getString("kind");
            Map<Long, Integer> counts = memberCounts(Collections.singleton(t.id));
            Integer in = loadChatReadState(me).get(t.id);
            for (int i = 0; i < rows.length(); i++) {
                JSONObject m = rows.getJSONObject(i);
                list.add(buildMessage(m, me, in == null ? 0 : in, 0, kind));
                collectUsers(m, ids);
            }
            res.chats.add(buildChat(c, me, counts));
        } else {
            Map<Long, Integer> readInbox = new HashMap<>();
            Map<Long, Integer> readOutbox = new HashMap<>();
            loadReadState(me, readInbox, readOutbox);
            Integer in = readInbox.get(t.id);
            Integer out = readOutbox.get(t.id);
            for (int i = 0; i < rows.length(); i++) {
                list.add(buildMessage(rows.getJSONObject(i), me, in == null ? 0 : in, out == null ? 0 : out, null));
            }
            ids.add(t.id);
        }
        if (ascending) {
            Collections.reverse(list);   // the app always expects newest first
        }
        res.messages.addAll(list);
        res.users.addAll(loadUsers(ids, me));
        return res;
    }

    private static TLObject sendMessage(long me, TLRPC.TL_messages_sendMessage req) throws Exception {
        Target t = target(req.peer, me);
        String text = req.message == null ? "" : req.message;
        if (text.trim().isEmpty()) {
            throw new RpcError(400, "MESSAGE_EMPTY");
        }
        if (text.length() > 4096) {
            throw new RpcError(400, "MESSAGE_TOO_LONG");
        }
        JSONObject body = new JSONObject();
        body.put("sender_id", me);
        body.put(t.chat ? "chat_id" : "receiver_id", t.id);
        body.put("text", text);
        SupabaseClient.Response r = SupabaseClient.rest("POST", "/rest/v1/messages", body.toString(), "return=representation");
        if (r.code < 200 || r.code >= 300) {
            throw new RpcError(400, t.chat ? "CHAT_WRITE_FORBIDDEN" : "PEER_ID_INVALID");
        }
        JSONObject row = new JSONArray(r.body).getJSONObject(0);

        TLRPC.TL_updateShortSentMessage res = new TLRPC.TL_updateShortSentMessage();
        res.out = true;
        res.id = row.getInt("id");
        res.pts = row.getInt("version");
        res.pts_count = 1;
        res.date = (int) parseDate(row.getString("created_at"));
        res.entities = new ArrayList<>();
        return res;
    }

    private static TLObject readHistory(int account, long me, Target t, int maxId) throws Exception {
        if (maxId > 0) {
            if (t.chat) {
                markChatRead(me, t.id, maxId);
            } else {
                JSONArray arr = new JSONArray();
                JSONObject o = new JSONObject();
                o.put("owner", me);
                o.put("peer", t.id);
                o.put("read_inbox_max_id", maxId);
                arr.put(o);
                SupabaseClient.rest("POST", "/rest/v1/read_state?on_conflict=owner,peer", arr.toString(), "resolution=merge-duplicates,return=minimal");
            }
        }
        TLRPC.TL_messages_affectedMessages res = new TLRPC.TL_messages_affectedMessages();
        res.pts = MessagesStorage.getInstance(account).getLastPtsValue();
        res.pts_count = 0;
        return res;
    }

    private static void markChatRead(long me, long chatId, int maxId) throws Exception {
        if (maxId <= 0) {
            return;
        }
        JSONArray arr = new JSONArray();
        JSONObject o = new JSONObject();
        o.put("owner", me);
        o.put("chat_id", chatId);
        o.put("read_inbox_max_id", maxId);
        arr.put(o);
        SupabaseClient.rest("POST", "/rest/v1/chat_read_state?on_conflict=owner,chat_id", arr.toString(), "resolution=merge-duplicates,return=minimal");
    }

    private static TLObject getState() throws Exception {
        TLRPC.TL_updates_state state = new TLRPC.TL_updates_state();
        state.pts = maxMessageId();
        state.qts = 0;
        state.date = (int) (System.currentTimeMillis() / 1000);
        state.seq = SEQ;
        state.unread_count = 0;
        return state;
    }

    private static TLObject getDifference(long me, TLRPC.TL_updates_getDifference req) throws Exception {
        JSONArray rows = SupabaseClient.restArray("/rest/v1/messages?select=" + MSG_COLS
                + "&version=gt." + req.pts + "&order=version.asc&limit=" + MAX_ROWS);
        int now = (int) (System.currentTimeMillis() / 1000);
        if (rows.length() == 0) {
            TLRPC.TL_updates_differenceEmpty empty = new TLRPC.TL_updates_differenceEmpty();
            empty.date = now;
            empty.seq = SEQ;
            return empty;
        }

        Map<Long, Integer> readInbox = new HashMap<>();
        Map<Long, Integer> readOutbox = new HashMap<>();
        loadReadState(me, readInbox, readOutbox);
        Map<Long, Integer> chatRead = loadChatReadState(me);
        Set<Long> chatIds = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject m = rows.getJSONObject(i);
            if (isChatRow(m)) {
                chatIds.add(m.getLong("chat_id"));
            }
        }
        Map<Long, JSONObject> chats = loadChats(chatIds);
        Map<Long, Integer> counts = memberCounts(chatIds);

        TLRPC.TL_updates_difference diff = new TLRPC.TL_updates_difference();
        diff.new_messages = new ArrayList<>();
        diff.new_encrypted_messages = new ArrayList<>();
        diff.other_updates = new ArrayList<>();
        diff.chats = new ArrayList<>();
        diff.users = new ArrayList<>();

        Set<Long> ids = new HashSet<>();
        ids.add(me);
        int maxId = req.pts;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject m = rows.getJSONObject(i);
            maxId = Math.max(maxId, m.getInt("version"));
            TLRPC.Message built;
            if (isChatRow(m)) {
                long cid = m.getLong("chat_id");
                JSONObject c = chats.get(cid);
                if (c == null) {
                    continue;
                }
                Integer in = chatRead.get(cid);
                built = buildMessage(m, me, in == null ? 0 : in, 0, c.getString("kind"));
                collectUsers(m, ids);
            } else {
                long peer = peerOf(m, me);
                Integer in = readInbox.get(peer);
                Integer out = readOutbox.get(peer);
                built = buildMessage(m, me, in == null ? 0 : in, out == null ? 0 : out, null);
                ids.add(peer);
            }
            if (m.getInt("created_version") > req.pts) {
                diff.new_messages.add(built);             // the app has never seen this message
            } else {
                TL_update.TL_updateEditMessage edit = new TL_update.TL_updateEditMessage();   // known message, new text
                edit.message = built;
                edit.pts = m.getInt("version");
                edit.pts_count = 1;
                diff.other_updates.add(edit);
            }
        }
        for (JSONObject c : chats.values()) {
            diff.chats.add(buildChat(c, me, counts));
        }
        diff.users.addAll(loadUsers(ids, me));

        TLRPC.TL_updates_state state = new TLRPC.TL_updates_state();
        state.pts = maxId;
        state.qts = 0;
        state.date = now;
        state.seq = SEQ;
        state.unread_count = 0;
        diff.state = state;
        return diff;
    }

    // ------------------------------------------------------------------ groups, supergroups, channels

    private static TLRPC.TL_updates createChatCommon(long me, String kind, String title, String about, List<Long> members) throws Exception {
        JSONArray memberIds = new JSONArray();
        for (Long id : members) {
            memberIds.put(id.longValue());
        }
        JSONObject body = new JSONObject();
        body.put("p_kind", kind);
        body.put("p_title", title == null ? "" : title);
        body.put("p_about", about == null ? "" : about);
        body.put("p_members", memberIds);
        JSONObject created = rpc("create_chat", body);
        long cid = created.getLong("chat_id");
        int mid = created.getInt("message_id");

        JSONObject chat = chatRow(cid);
        JSONArray msgRows = SupabaseClient.restArray("/rest/v1/messages?select=" + MSG_COLS + "&id=eq." + mid);
        Map<Long, Integer> counts = memberCounts(Collections.singleton(cid));

        TLRPC.TL_updates updates = emptyUpdates();
        updates.chats.add(buildChat(chat, me, counts));
        TL_update.TL_updateNewMessage nm = new TL_update.TL_updateNewMessage();
        nm.message = buildMessage(msgRows.getJSONObject(0), me, 0, 0, kind);
        nm.pts = msgRows.getJSONObject(0).getInt("version");
        nm.pts_count = 1;
        updates.updates.add(nm);

        Set<Long> ids = new HashSet<>(members);
        ids.add(me);
        updates.users.addAll(loadUsers(ids, me));
        return updates;
    }

    private static TLRPC.TL_updates emptyUpdates() {
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.updates = new ArrayList<>();
        u.users = new ArrayList<>();
        u.chats = new ArrayList<>();
        u.date = (int) (System.currentTimeMillis() / 1000);
        u.seq = 0;
        return u;
    }

    private static TLObject invited(TLRPC.Updates updates) {
        TLRPC.TL_messages_invitedUsers res = new TLRPC.TL_messages_invitedUsers();
        res.updates = updates;
        res.missing_invitees = new ArrayList<>();
        return res;
    }

    private static void addMembers(long chatId, List<Long> userIds) throws Exception {
        JSONArray arr = new JSONArray();
        for (Long id : userIds) {
            arr.put(id.longValue());
        }
        JSONObject body = new JSONObject();
        body.put("p_chat", chatId);
        body.put("p_members", arr);
        rpc("add_chat_members", body);
    }

    private static TLObject getFullChat(long me, long chatId) throws Exception {
        JSONObject c = chatRow(chatId);
        String kind = c.getString("kind");
        JSONArray members = SupabaseClient.restArray("/rest/v1/chat_members?select=user_id,role,inviter_id,joined_at&chat_id=eq."
                + chatId + "&order=joined_at.asc&limit=500");
        Map<Long, Integer> counts = new HashMap<>();
        counts.put(chatId, members.length());
        Integer read = loadChatReadState(me).get(chatId);

        Set<Long> ids = new HashSet<>();
        ids.add(me);
        TLRPC.TL_chatParticipants ps = new TLRPC.TL_chatParticipants();
        ps.chat_id = chatId;
        ps.version = 1;
        ps.admin_id = c.getLong("creator_id");
        ps.participants = new ArrayList<>();
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.getJSONObject(i);
            long uid = m.getLong("user_id");
            ids.add(uid);
            TLRPC.ChatParticipant p;
            if ("creator".equals(m.optString("role"))) {
                p = new TLRPC.TL_chatParticipantCreator();
            } else {
                p = new TLRPC.TL_chatParticipant();
                p.inviter_id = m.isNull("inviter_id") ? 0 : m.getLong("inviter_id");
            }
            p.user_id = uid;
            p.date = (int) parseDate(m.getString("joined_at"));
            ps.participants.add(p);
        }

        TLRPC.ChatFull full;
        if ("group".equals(kind)) {
            TLRPC.TL_chatFull f = new TLRPC.TL_chatFull();
            f.participants = ps;
            full = f;
        } else {
            TLRPC.TL_channelFull f = new TLRPC.TL_channelFull();
            f.can_view_participants = true;
            f.admins_count = 1;
            full = f;
        }
        full.id = chatId;
        full.about = c.optString("about", "");
        full.participants_count = members.length();
        full.chat_photo = new TLRPC.TL_photoEmpty();
        full.notify_settings = new TLRPC.TL_peerNotifySettings();
        full.read_inbox_max_id = read == null ? 0 : read;
        full.read_outbox_max_id = 0;
        full.unread_count = 0;

        JSONArray invites = SupabaseClient.restArray("/rest/v1/chat_invites?select=code,creator_id,created_at,revoked&chat_id=eq."
                + chatId + "&revoked=eq.false&order=created_at.desc&limit=1");
        if (invites.length() > 0) {
            JSONObject inv = invites.getJSONObject(0);
            full.exported_invite = inviteObject(inv.getString("code"), inv.getLong("creator_id"), inv.getString("created_at"), false);
        }

        TLRPC.TL_messages_chatFull res = new TLRPC.TL_messages_chatFull();
        res.full_chat = full;
        res.chats = new ArrayList<>();
        res.chats.add(buildChat(c, me, counts));
        res.users = new ArrayList<>(loadUsers(ids, me));
        return res;
    }

    private static TLObject getChannelParticipants(long me, TLRPC.TL_channels_getParticipants req) throws Exception {
        long chatId = req.channel.channel_id;
        JSONObject c = chatRow(chatId);
        JSONArray members = SupabaseClient.restArray("/rest/v1/chat_members?select=user_id,role,inviter_id,joined_at&chat_id=eq."
                + chatId + "&order=joined_at.asc&limit=500");
        boolean adminsOnly = req.filter instanceof TLRPC.TL_channelParticipantsAdmins;

        TLRPC.TL_channels_channelParticipants res = new TLRPC.TL_channels_channelParticipants();
        res.participants = new ArrayList<>();
        res.users = new ArrayList<>();
        res.chats = new ArrayList<>();
        Set<Long> ids = new HashSet<>();
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.getJSONObject(i);
            long uid = m.getLong("user_id");
            boolean creator = "creator".equals(m.optString("role"));
            if (adminsOnly && !creator) {
                continue;
            }
            TLRPC.ChannelParticipant p;
            if (creator) {
                p = new TLRPC.TL_channelParticipantCreator();
                p.admin_rights = allAdminRights();
            } else {
                p = new TLRPC.TL_channelParticipant();
                p.inviter_id = m.isNull("inviter_id") ? 0 : m.getLong("inviter_id");
            }
            p.user_id = uid;
            p.peer = peerUser(uid);
            p.self = uid == me;
            p.date = (int) parseDate(m.getString("joined_at"));
            res.participants.add(p);
            ids.add(uid);
        }
        res.count = res.participants.size();
        Map<Long, Integer> counts = new HashMap<>();
        counts.put(chatId, members.length());
        res.chats.add(buildChat(c, me, counts));
        res.users.addAll(loadUsers(ids, me));
        return res;
    }

    private static TLObject getChats(long me, List<Long> ids) throws Exception {
        TLRPC.TL_messages_chats res = new TLRPC.TL_messages_chats();
        res.chats = new ArrayList<>();
        Set<Long> set = new HashSet<>(ids);
        Map<Long, JSONObject> rows = loadChats(set);
        Map<Long, Integer> counts = memberCounts(set);
        for (JSONObject c : rows.values()) {
            res.chats.add(buildChat(c, me, counts));
        }
        res.count = res.chats.size();
        return res;
    }

    /** Everyone I chat with, plus members of my groups: there is no phone book on this server. */
    private static TLObject getContacts(long me) throws Exception {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        JSONArray rows = SupabaseClient.restArray("/rest/v1/messages?select=sender_id,receiver_id&chat_id=is.null&order=id.desc&limit=" + MAX_ROWS);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject m = rows.getJSONObject(i);
            long other = m.getLong("sender_id") == me ? m.getLong("receiver_id") : m.getLong("sender_id");
            if (other != me) {
                ids.add(other);
            }
        }
        JSONArray members = SupabaseClient.restArray("/rest/v1/chat_members?select=user_id&limit=2000");
        for (int i = 0; i < members.length(); i++) {
            long uid = members.getJSONObject(i).getLong("user_id");
            if (uid != me) {
                ids.add(uid);
            }
        }
        TLRPC.TL_contacts_contacts res = new TLRPC.TL_contacts_contacts();
        res.contacts = new ArrayList<>();
        res.users = new ArrayList<>();
        res.saved_count = 0;
        if (ids.isEmpty()) {
            return res;
        }
        for (TLRPC.User u : loadUsers(ids, me)) {
            u.contact = true;
            res.users.add(u);
            TLRPC.TL_contact contact = new TLRPC.TL_contact();
            contact.user_id = u.id;
            contact.mutual = true;
            res.contacts.add(contact);
        }
        return res;
    }

    private static TLObject search(long me, TLRPC.TL_contacts_search req) throws Exception {
        TLRPC.TL_contacts_found res = new TLRPC.TL_contacts_found();
        res.my_results = new ArrayList<>();
        res.results = new ArrayList<>();
        res.chats = new ArrayList<>();
        res.users = new ArrayList<>();

        String q = req.q == null ? "" : req.q.replaceAll("[,()*%\\\\\"'@+]", "").trim();
        if (q.length() < 2) {
            return res;
        }
        String enc = URLEncoder.encode(q, "UTF-8");
        String digits = SupabaseClient.normalizePhone(q) != null ? q.replaceAll("[^0-9]", "") : "";
        String or = "first_name.ilike.*" + enc + "*,last_name.ilike.*" + enc + "*,username.ilike.*" + enc + "*";
        if (digits.length() >= 4) {
            or += ",phone.like.*" + digits + "*";
        }
        JSONArray rows = SupabaseClient.restArray("/rest/v1/profiles?select=id,phone,first_name,last_name,username"
                + "&or=(" + or + ")&id=neq." + me + "&limit=20");
        for (int i = 0; i < rows.length(); i++) {
            TLRPC.User u = buildUser(rows.getJSONObject(i), me);
            res.users.add(u);
            res.results.add(peerUser(u.id));
        }
        return res;
    }

    // ------------------------------------------------------------------ usernames

    private static final Pattern USERNAME = Pattern.compile("^[a-z][a-z0-9_]{4,31}$");

    private static String cleanUsername(String raw) throws RpcError {
        String u = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (u.startsWith("@")) {
            u = u.substring(1);
        }
        if (!USERNAME.matcher(u).matches()) {
            throw new RpcError(400, "USERNAME_INVALID");
        }
        return u;
    }

    /** true = free (or already mine), false = taken. */
    private static TLObject checkUsername(long me, String raw) throws Exception {
        return usernameAvailable(raw, 0);
    }

    /** One shared name space for people, groups and channels. chatId 0 = checking for my own profile. */
    private static TLObject usernameAvailable(String raw, long chatId) throws Exception {
        String name = cleanUsername(raw);
        JSONObject body = new JSONObject();
        body.put("p_name", name);
        if (chatId != 0) {
            body.put("p_for_chat", chatId);
        }
        String answer = rpcRaw("username_available", body).trim();
        return "true".equals(answer) ? new TLRPC.TL_boolTrue() : new TLRPC.TL_boolFalse();
    }

    private static TLObject updateChatUsername(long chatId, String raw) throws Exception {
        String name = raw == null ? "" : raw.trim();
        JSONObject body = new JSONObject();
        body.put("p_chat", chatId);
        body.put("p_username", name.isEmpty() ? JSONObject.NULL : cleanUsername(name));
        rpc("set_chat_username", body);
        return new TLRPC.TL_boolTrue();
    }


    // ------------------------------------------------------------------ editing

    private static TLObject editMessage(long me, TLRPC.TL_messages_editMessage req) throws Exception {
        JSONObject body = new JSONObject();
        body.put("p_id", req.id);
        body.put("p_text", req.message == null ? "" : req.message);
        JSONObject row = rpc("edit_message", body);
        if (row.length() == 0) {
            throw new RpcError(400, "MESSAGE_ID_INVALID");
        }

        TLRPC.TL_updates updates = emptyUpdates();
        Set<Long> ids = new HashSet<>();
        ids.add(me);
        TLRPC.Message msg;
        if (isChatRow(row)) {
            long cid = row.getLong("chat_id");
            JSONObject c = chatRow(cid);
            Integer in = loadChatReadState(me).get(cid);
            msg = buildMessage(row, me, in == null ? 0 : in, 0, c.getString("kind"));
            updates.chats.add(buildChat(c, me, memberCounts(Collections.singleton(cid))));
            collectUsers(row, ids);
        } else {
            Map<Long, Integer> readInbox = new HashMap<>();
            Map<Long, Integer> readOutbox = new HashMap<>();
            loadReadState(me, readInbox, readOutbox);
            long peer = peerOf(row, me);
            Integer in = readInbox.get(peer);
            Integer out = readOutbox.get(peer);
            msg = buildMessage(row, me, in == null ? 0 : in, out == null ? 0 : out, null);
            ids.add(peer);
        }
        TL_update.TL_updateEditMessage edit = new TL_update.TL_updateEditMessage();
        edit.message = msg;
        edit.pts = row.getInt("version");
        edit.pts_count = 1;
        updates.updates.add(edit);
        updates.users.addAll(loadUsers(ids, me));
        return updates;
    }

    // ------------------------------------------------------------------ privacy rules

    private static String privacyKey(TLRPC.InputPrivacyKey k) throws RpcError {
        if (k instanceof TLRPC.TL_inputPrivacyKeyStatusTimestamp) return "last_seen";
        if (k instanceof TLRPC.TL_inputPrivacyKeyPhoneNumber) return "phone_number";
        if (k instanceof TLRPC.TL_inputPrivacyKeyChatInvite) return "invite";
        if (k instanceof TLRPC.TL_inputPrivacyKeyPhoneCall) return "calls";
        if (k instanceof TLRPC.TL_inputPrivacyKeyPhoneP2P) return "p2p";
        if (k instanceof TLRPC.TL_inputPrivacyKeyProfilePhoto) return "photo";
        if (k instanceof TLRPC.TL_inputPrivacyKeyForwards) return "forwards";
        if (k instanceof TLRPC.TL_inputPrivacyKeyAbout) return "about";
        if (k instanceof TLRPC.TL_inputPrivacyKeyBirthday) return "birthday";
        if (k instanceof TLRPC.TL_inputPrivacyKeySavedMusic) return "music";
        if (k instanceof TLRPC.TL_inputPrivacyKeyVoiceMessages) return "voices";
        if (k instanceof TLRPC.TL_inputPrivacyKeyNoPaidMessages) return "no_paid";
        if (k instanceof TLRPC.TL_inputPrivacyKeyAddedByPhone) return "added_by_phone";
        if (k instanceof TLRPC.TL_inputPrivacyKeyStarGiftsAutoSave) return "gifts";
        throw new RpcError(400, "PRIVACY_KEY_INVALID");
    }

    private static JSONArray defaultRules(String key) throws Exception {
        boolean contacts = "phone_number".equals(key) || "p2p".equals(key) || "birthday".equals(key);
        return new JSONArray().put(new JSONObject().put("t", contacts ? "allow_contacts" : "allow_all"));
    }

    private static TLObject getPrivacy(long me, TLRPC.InputPrivacyKey k) throws Exception {
        String key = privacyKey(k);
        JSONArray rows = SupabaseClient.restArray("/rest/v1/privacy_settings?select=rules&owner=eq." + me + "&key=eq." + key + "&limit=1");
        JSONArray rules = rows.length() > 0 ? rows.getJSONObject(0).getJSONArray("rules") : defaultRules(key);
        return privacyResponse(me, rules);
    }

    private static TLObject setPrivacy(long me, TL_account.setPrivacy req) throws Exception {
        String key = privacyKey(req.key);
        JSONArray rules = new JSONArray();
        for (TLRPC.InputPrivacyRule r : req.rules) {
            JSONObject o = new JSONObject();
            if (r instanceof TLRPC.TL_inputPrivacyValueAllowAll) {
                o.put("t", "allow_all");
            } else if (r instanceof TLRPC.TL_inputPrivacyValueDisallowAll) {
                o.put("t", "disallow_all");
            } else if (r instanceof TLRPC.TL_inputPrivacyValueAllowContacts) {
                o.put("t", "allow_contacts");
            } else if (r instanceof TLRPC.TL_inputPrivacyValueDisallowContacts) {
                o.put("t", "disallow_contacts");
            } else if (r instanceof TLRPC.TL_inputPrivacyValueAllowUsers) {
                o.put("t", "allow_users").put("ids", new JSONArray(inputUserIds(((TLRPC.TL_inputPrivacyValueAllowUsers) r).users, me)));
            } else if (r instanceof TLRPC.TL_inputPrivacyValueDisallowUsers) {
                o.put("t", "disallow_users").put("ids", new JSONArray(inputUserIds(((TLRPC.TL_inputPrivacyValueDisallowUsers) r).users, me)));
            } else if (r instanceof TLRPC.TL_inputPrivacyValueAllowChatParticipants) {
                o.put("t", "allow_chats").put("ids", new JSONArray(((TLRPC.TL_inputPrivacyValueAllowChatParticipants) r).chats));
            } else if (r instanceof TLRPC.TL_inputPrivacyValueDisallowChatParticipants) {
                o.put("t", "disallow_chats").put("ids", new JSONArray(((TLRPC.TL_inputPrivacyValueDisallowChatParticipants) r).chats));
            } else {
                continue;   // premium / bots / close friends rules do not exist here
            }
            rules.put(o);
        }
        if (rules.length() == 0) {
            rules = defaultRules(key);
        }
        JSONArray rows = new JSONArray();
        rows.put(new JSONObject().put("owner", me).put("key", key).put("rules", rules).put("updated_at", java.time.OffsetDateTime.now().toString()));
        SupabaseClient.Response r = SupabaseClient.rest("POST", "/rest/v1/privacy_settings?on_conflict=owner,key", rows.toString(), "resolution=merge-duplicates,return=minimal");
        if (r.code < 200 || r.code >= 300) {
            throw new RpcError(500, "SERVER_NOT_READY_RUN_SCHEMA_SQL");
        }
        return privacyResponse(me, rules);
    }

    private static TL_account.privacyRules privacyResponse(long me, JSONArray rules) throws Exception {
        TL_account.privacyRules res = new TL_account.privacyRules();
        res.rules = new ArrayList<>();
        res.chats = new ArrayList<>();
        res.users = new ArrayList<>();
        Set<Long> userIds = new HashSet<>();
        Set<Long> chatIds = new HashSet<>();
        for (int i = 0; i < rules.length(); i++) {
            JSONObject o = rules.getJSONObject(i);
            String t = o.getString("t");
            ArrayList<Long> ids = new ArrayList<>();
            JSONArray arr = o.optJSONArray("ids");
            for (int j = 0; arr != null && j < arr.length(); j++) {
                ids.add(arr.getLong(j));
            }
            switch (t) {
                case "allow_all":
                    res.rules.add(new TLRPC.TL_privacyValueAllowAll());
                    break;
                case "disallow_all":
                    res.rules.add(new TLRPC.TL_privacyValueDisallowAll());
                    break;
                case "allow_contacts":
                    res.rules.add(new TLRPC.TL_privacyValueAllowContacts());
                    break;
                case "disallow_contacts":
                    res.rules.add(new TLRPC.TL_privacyValueDisallowContacts());
                    break;
                case "allow_users": {
                    TLRPC.TL_privacyValueAllowUsers r = new TLRPC.TL_privacyValueAllowUsers();
                    r.users = ids;
                    userIds.addAll(ids);
                    res.rules.add(r);
                    break;
                }
                case "disallow_users": {
                    TLRPC.TL_privacyValueDisallowUsers r = new TLRPC.TL_privacyValueDisallowUsers();
                    r.users = ids;
                    userIds.addAll(ids);
                    res.rules.add(r);
                    break;
                }
                case "allow_chats": {
                    TLRPC.TL_privacyValueAllowChatParticipants r = new TLRPC.TL_privacyValueAllowChatParticipants();
                    r.chats = ids;
                    chatIds.addAll(ids);
                    res.rules.add(r);
                    break;
                }
                case "disallow_chats": {
                    TLRPC.TL_privacyValueDisallowChatParticipants r = new TLRPC.TL_privacyValueDisallowChatParticipants();
                    r.chats = ids;
                    chatIds.addAll(ids);
                    res.rules.add(r);
                    break;
                }
                default:
                    break;
            }
        }
        res.users.addAll(loadUsers(userIds, me));
        Map<Long, JSONObject> chats = loadChats(chatIds);
        Map<Long, Integer> counts = memberCounts(chatIds);
        for (JSONObject c : chats.values()) {
            res.chats.add(buildChat(c, me, counts));
        }
        return res;
    }

    // ------------------------------------------------------------------ invite links

    private static final String INVITE_PREFIX = "https://t.me/+";

    private static TLRPC.TL_chatInviteExported inviteObject(String code, long adminId, String createdAt, boolean revoked) {
        TLRPC.TL_chatInviteExported i = new TLRPC.TL_chatInviteExported();
        i.link = INVITE_PREFIX + code;
        i.admin_id = adminId;
        i.date = (int) parseDate(createdAt);
        i.permanent = true;
        i.revoked = revoked;
        return i;
    }

    private static TLObject exportInvite(long me, Target t) throws Exception {
        if (!t.chat) {
            throw new RpcError(400, "PEER_ID_INVALID");
        }
        JSONObject body = new JSONObject();
        body.put("p_chat", t.id);
        String code = rpc("create_chat_invite", body).getString("code");
        return inviteObject(code, me, java.time.OffsetDateTime.now().toString(), false);
    }

    private static TLObject listInvites(long me, Target t, boolean revoked) throws Exception {
        if (!t.chat) {
            throw new RpcError(400, "PEER_ID_INVALID");
        }
        JSONArray rows = SupabaseClient.restArray("/rest/v1/chat_invites?select=code,creator_id,created_at,revoked&chat_id=eq." + t.id
                + "&revoked=eq." + revoked + "&order=created_at.desc&limit=50");
        TLRPC.TL_messages_exportedChatInvites res = new TLRPC.TL_messages_exportedChatInvites();
        res.invites = new ArrayList<>();
        res.users = new ArrayList<>();
        Set<Long> ids = new HashSet<>();
        ids.add(me);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            res.invites.add(inviteObject(r.getString("code"), r.getLong("creator_id"), r.getString("created_at"), r.getBoolean("revoked")));
            ids.add(r.getLong("creator_id"));
        }
        if (res.invites.isEmpty() && !revoked) {
            // The app takes invites.get(0) without checking, so a chat must always have a link. Create it now.
            JSONObject body = new JSONObject();
            body.put("p_chat", t.id);
            String code = rpc("create_chat_invite", body).getString("code");
            res.invites.add(inviteObject(code, me, java.time.OffsetDateTime.now().toString(), false));
        }
        res.count = res.invites.size();
        res.users.addAll(loadUsers(ids, me));
        return res;
    }

    private static TLObject checkInvite(long me, String hash) throws Exception {
        JSONObject body = new JSONObject();
        body.put("p_code", hash == null ? "" : hash);
        JSONObject info = rpc("check_chat_invite", body);
        long chatId = info.getLong("chat_id");
        if (info.getBoolean("already_member")) {
            JSONObject c = chatRow(chatId);
            TLRPC.TL_chatInviteAlready already = new TLRPC.TL_chatInviteAlready();
            already.chat = buildChat(c, me, memberCounts(Collections.singleton(chatId)));
            return already;
        }
        String kind = info.getString("kind");
        TLRPC.TL_chatInvite invite = new TLRPC.TL_chatInvite();
        invite.channel = !"group".equals(kind);
        invite.broadcast = "channel".equals(kind);
        invite.megagroup = "supergroup".equals(kind);
        invite.title = info.getString("title");
        invite.about = info.optString("about", "");
        invite.photo = new TLRPC.TL_photoEmpty();
        invite.participants_count = info.getInt("members");
        invite.participants = new ArrayList<>();
        return invite;
    }

    private static TLObject importInvite(long me, String hash) throws Exception {
        JSONObject body = new JSONObject();
        body.put("p_code", hash == null ? "" : hash);
        long chatId = rpc("join_chat_by_invite", body).getLong("chat_id");
        JSONObject c = chatRow(chatId);
        TLRPC.TL_updates updates = emptyUpdates();
        updates.chats.add(buildChat(c, me, memberCounts(Collections.singleton(chatId))));
        Set<Long> ids = new HashSet<>();
        ids.add(me);
        updates.users.addAll(loadUsers(ids, me));
        TLRPC.TL_chatInviteJoinResultOk ok = new TLRPC.TL_chatInviteJoinResultOk();
        ok.updates = updates;
        return ok;
    }

    private static TLObject updateUsername(String raw) throws Exception {
        String name = raw == null ? "" : raw.trim();
        JSONObject body = new JSONObject();
        body.put("new_username", name.isEmpty() ? JSONObject.NULL : cleanUsername(name));
        SupabaseClient.Response r = SupabaseClient.rest("POST", "/rest/v1/rpc/set_username", body.toString(), null);
        if (r.code < 200 || r.code >= 300) {
            String text = r.body == null ? "" : r.body;
            if (r.code == 409 || text.contains("USERNAME_OCCUPIED")) {
                throw new RpcError(400, "USERNAME_OCCUPIED");
            }
            if (text.contains("PGRST202") || r.code == 404) {
                throw new RpcError(500, "SERVER_NOT_READY_RUN_003_SQL");
            }
            throw new RpcError(400, "USERNAME_INVALID");
        }
        return buildUser(new JSONObject(r.body), SupabaseClient.myId());
    }

    // ------------------------------------------------------------------ helpers

    private static String rpcRaw(String fn, JSONObject body) throws Exception {
        SupabaseClient.Response r = SupabaseClient.rest("POST", "/rest/v1/rpc/" + fn, body.toString(), null);
        String text = r.body == null ? "" : r.body;
        if (r.code < 200 || r.code >= 300) {
            if (r.code == 404 || text.contains("PGRST202")) {
                throw new RpcError(500, "SERVER_NOT_READY_RUN_SCHEMA_SQL");
            }
            String msg = "";
            try {
                msg = new JSONObject(text).optString("message", "");
            } catch (Exception ignore) {
            }
            throw new RpcError(400, msg.isEmpty() ? "REQUEST_FAILED" : msg);
        }
        return text;
    }

    private static JSONObject rpc(String fn, JSONObject body) throws Exception {
        String text = rpcRaw(fn, body);
        return text.trim().startsWith("{") ? new JSONObject(text) : new JSONObject();
    }

    /** Adds the sender and, for "added to the group" service messages, the added user. */
    private static void collectUsers(JSONObject m, Set<Long> ids) throws Exception {
        ids.add(m.getLong("sender_id"));
        if (!m.isNull("action") && "add".equals(m.optString("action"))) {
            try {
                ids.add(Long.parseLong(m.getString("text").trim()));
            } catch (NumberFormatException ignore) {
            }
        }
    }

    private static boolean isChatRow(JSONObject m) {
        return !m.isNull("chat_id");
    }

    private static long peerOf(JSONObject m, long me) throws Exception {
        long sender = m.getLong("sender_id");
        return sender == me ? m.getLong("receiver_id") : sender;
    }

    private static Target target(TLRPC.InputPeer peer, long me) throws RpcError {
        if (peer instanceof TLRPC.TL_inputPeerSelf) {
            return new Target(false, me);
        }
        if (peer instanceof TLRPC.TL_inputPeerUser && peer.user_id != 0) {
            return new Target(false, peer.user_id);
        }
        if (peer instanceof TLRPC.TL_inputPeerChat && peer.chat_id != 0) {
            return new Target(true, peer.chat_id);
        }
        if (peer instanceof TLRPC.TL_inputPeerChannel && peer.channel_id != 0) {
            return new Target(true, peer.channel_id);
        }
        throw new RpcError(400, "PEER_ID_INVALID");
    }

    private static ArrayList<Long> inputUserIds(List<TLRPC.InputUser> users, long me) {
        ArrayList<Long> ids = new ArrayList<>();
        if (users == null) {
            return ids;
        }
        for (TLRPC.InputUser u : users) {
            if (u instanceof TLRPC.TL_inputUser) {
                ids.add(u.user_id);
            } else if (u instanceof TLRPC.TL_inputUserSelf) {
                ids.add(me);
            }
        }
        return ids;
    }

    private static TLRPC.TL_peerUser peerUser(long id) {
        TLRPC.TL_peerUser p = new TLRPC.TL_peerUser();
        p.user_id = id;
        return p;
    }

    private static TLRPC.Peer chatPeer(String kind, long id) {
        if ("group".equals(kind)) {
            TLRPC.TL_peerChat p = new TLRPC.TL_peerChat();
            p.chat_id = id;
            return p;
        }
        TLRPC.TL_peerChannel p = new TLRPC.TL_peerChannel();
        p.channel_id = id;
        return p;
    }

    private static long parseDate(String iso) {
        try {
            return OffsetDateTime.parse(iso).toEpochSecond();
        } catch (Exception e) {
            return System.currentTimeMillis() / 1000;
        }
    }

    private static TLRPC.TL_chatAdminRights allAdminRights() {
        TLRPC.TL_chatAdminRights r = new TLRPC.TL_chatAdminRights();
        r.change_info = true;
        r.post_messages = true;
        r.edit_messages = true;
        r.delete_messages = true;
        r.ban_users = true;
        r.invite_users = true;
        r.pin_messages = true;
        r.add_admins = true;
        return r;
    }

    /** kind is null for 1:1 messages, otherwise group / supergroup / channel. */
    private static TLRPC.Message buildMessage(JSONObject m, long me, int readInboxMax, int readOutboxMax, String kind) throws Exception {
        boolean chat = isChatRow(m);
        long sender = m.getLong("sender_id");
        int id = m.getInt("id");
        String text = m.getString("text");
        String action = m.isNull("action") ? "" : m.optString("action", "");

        TLRPC.Message msg;
        if (!action.isEmpty()) {
            TLRPC.TL_messageService s = new TLRPC.TL_messageService();
            if ("add".equals(action)) {
                TLRPC.TL_messageActionChatAddUser a = new TLRPC.TL_messageActionChatAddUser();
                a.users = new ArrayList<>();
                try {
                    a.users.add(Long.parseLong(text.trim()));
                } catch (NumberFormatException e) {
                    a.users.add(sender);
                }
                s.action = a;
            } else if ("join".equals(action)) {
                if ("group".equals(kind)) {
                    TLRPC.TL_messageActionChatJoinedByLink a = new TLRPC.TL_messageActionChatJoinedByLink();
                    a.inviter_id = sender;
                    s.action = a;
                } else {
                    TLRPC.TL_messageActionChatAddUser a = new TLRPC.TL_messageActionChatAddUser();
                    a.users = new ArrayList<>();
                    a.users.add(sender);
                    s.action = a;
                }
            } else if ("group".equals(kind)) {
                TLRPC.TL_messageActionChatCreate a = new TLRPC.TL_messageActionChatCreate();
                a.title = text;
                a.users = new ArrayList<>();
                a.users.add(sender);
                s.action = a;
            } else {
                TLRPC.TL_messageActionChannelCreate a = new TLRPC.TL_messageActionChannelCreate();
                a.title = text;
                s.action = a;
            }
            msg = s;
        } else {
            TLRPC.TL_message tm = new TLRPC.TL_message();
            tm.message = text;
            tm.media = new TLRPC.TL_messageMediaEmpty();
            msg = tm;
        }
        msg.id = id;
        msg.date = (int) parseDate(m.getString("created_at"));
        msg.out = sender == me;
        if (!m.isNull("edited_at")) {
            msg.edit_date = (int) parseDate(m.getString("edited_at"));
            msg.flags |= TLRPC.MESSAGE_FLAG_EDITED;
        }

        if (chat) {
            long cid = m.getLong("chat_id");
            msg.peer_id = chatPeer(kind, cid);
            msg.dialog_id = -cid;
            if ("channel".equals(kind)) {
                msg.post = true;   // channel posts carry no individual sender
            } else {
                msg.from_id = peerUser(sender);
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
            }
            msg.unread = !msg.out && id > readInboxMax;
        } else {
            long receiver = m.getLong("receiver_id");
            msg.from_id = peerUser(sender);
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
            msg.peer_id = peerUser(receiver);   // Telegram convention: peer_id is the recipient, from_id the sender
            msg.dialog_id = sender == me ? receiver : sender;
            msg.unread = msg.out ? id > readOutboxMax : id > readInboxMax;
        }
        return msg;
    }

    private static TLRPC.Chat buildChat(JSONObject c, long me, Map<Long, Integer> counts) throws Exception {
        String kind = c.getString("kind");
        long id = c.getLong("id");
        TLRPC.Chat chat;
        if ("group".equals(kind)) {
            chat = new TLRPC.TL_chat();
        } else {
            TLRPC.TL_channel ch = new TLRPC.TL_channel();
            ch.access_hash = 1;
            ch.flags |= 8192 | 131072;   // access_hash and participants_count are only saved when their flag bit is set
            ch.megagroup = "supergroup".equals(kind);
            ch.broadcast = "channel".equals(kind);
            chat = ch;
        }
        chat.id = id;
        chat.title = c.getString("title");
        chat.date = (int) parseDate(c.getString("created_at"));
        Integer n = counts.get(id);
        chat.participants_count = n == null ? 1 : n;
        chat.version = 1;
        chat.photo = new TLRPC.TL_chatPhotoEmpty();
        boolean creator = c.getLong("creator_id") == me;
        chat.creator = creator;
        if (!"group".equals(kind)) {
            String username = c.isNull("username") ? "" : c.optString("username", "");
            if (!username.isEmpty()) {
                chat.username = username;
                chat.flags |= 64;
                TLRPC.TL_username entry = new TLRPC.TL_username();
                entry.username = username;
                entry.active = true;
                entry.editable = true;
                entry.flags = 3;
                chat.usernames = new ArrayList<>();
                chat.usernames.add(entry);
                chat.flags2 |= 1;
            }
            if (creator) {
                chat.admin_rights = allAdminRights();
                chat.flags |= 16384;
            }
        }
        return chat;
    }

    private static TLRPC.User buildUser(JSONObject p, long me) throws Exception {
        TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = p.getLong("id");
        u.self = u.id == me;
        u.access_hash = 1;
        u.first_name = p.optString("first_name", "");
        u.last_name = p.optString("last_name", "");
        u.phone = p.optString("phone", "");
        String username = p.isNull("username") ? "" : p.optString("username", "");
        if (!username.isEmpty()) {
            u.username = username;
            u.flags |= 8;
            TLRPC.TL_username entry = new TLRPC.TL_username();
            entry.username = username;
            entry.active = true;
            entry.editable = true;
            entry.flags = 3;
            u.usernames = new ArrayList<>();
            u.usernames.add(entry);
        }
        u.flags |= 1 | 2 | 4 | 16 | 64;
        u.status = new TLRPC.TL_userStatusRecently();
        return u;
    }

    private static ArrayList<TLRPC.User> loadUsers(Set<Long> ids, long me) throws Exception {
        ArrayList<TLRPC.User> out = new ArrayList<>();
        if (ids.isEmpty()) {
            return out;
        }
        JSONArray rows = SupabaseClient.restArray("/rest/v1/profiles?select=id,phone,first_name,last_name,username&id=in.(" + join(ids) + ")");
        for (int i = 0; i < rows.length(); i++) {
            out.add(buildUser(rows.getJSONObject(i), me));
        }
        return out;
    }

    private static String join(Iterable<Long> ids) {
        StringBuilder sb = new StringBuilder();
        for (Long id : ids) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(id);
        }
        return sb.toString();
    }

    private static JSONObject chatRow(long chatId) throws Exception {
        JSONArray rows = SupabaseClient.restArray("/rest/v1/chats?select=" + CHAT_COLS + "&id=eq." + chatId + "&limit=1");
        if (rows.length() == 0) {
            throw new RpcError(400, "CHAT_ID_INVALID");
        }
        return rows.getJSONObject(0);
    }

    private static Map<Long, JSONObject> loadChats(Set<Long> ids) throws Exception {
        Map<Long, JSONObject> out = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        JSONArray rows = SupabaseClient.restArray("/rest/v1/chats?select=" + CHAT_COLS + "&id=in.(" + join(ids) + ")");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject c = rows.getJSONObject(i);
            out.put(c.getLong("id"), c);
        }
        return out;
    }

    private static Map<Long, Integer> memberCounts(Set<Long> ids) throws Exception {
        Map<Long, Integer> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        JSONArray rows = SupabaseClient.restArray("/rest/v1/chat_members?select=chat_id&chat_id=in.(" + join(ids) + ")&limit=5000");
        for (int i = 0; i < rows.length(); i++) {
            long cid = rows.getJSONObject(i).getLong("chat_id");
            Integer n = out.get(cid);
            out.put(cid, n == null ? 1 : n + 1);
        }
        return out;
    }

    private static void loadReadState(long me, Map<Long, Integer> readInbox, Map<Long, Integer> readOutbox) throws Exception {
        JSONArray rows = SupabaseClient.restArray("/rest/v1/read_state?select=owner,peer,read_inbox_max_id&or=(owner.eq." + me + ",peer.eq." + me + ")");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            long owner = r.getLong("owner");
            long peer = r.getLong("peer");
            int max = r.getInt("read_inbox_max_id");
            if (owner == me) {
                readInbox.put(peer, max);
            }
            if (peer == me && owner != me) {
                readOutbox.put(owner, max);
            }
        }
    }

    private static Map<Long, Integer> loadChatReadState(long me) throws Exception {
        Map<Long, Integer> out = new HashMap<>();
        JSONArray rows = SupabaseClient.restArray("/rest/v1/chat_read_state?select=chat_id,read_inbox_max_id&owner=eq." + me);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            out.put(r.getLong("chat_id"), r.getInt("read_inbox_max_id"));
        }
        return out;
    }

    /** Highest message id I can see (row level security limits this to my chats and 1:1 messages). */
    private static int maxMessageId() throws Exception {
        JSONArray rows = SupabaseClient.restArray("/rest/v1/messages?select=version&order=version.desc&limit=1");
        return rows.length() == 0 ? 0 : rows.getJSONObject(0).getInt("version");
    }

    // ------------------------------------------------------------------ "realtime" (polling)

    private static boolean polling = false;
    private static boolean pollInFlight = false;

    /** Checks for new messages every few seconds while the app is in the foreground. Safe to call repeatedly. */
    public static void startPolling() {
        AndroidUtilities.runOnUIThread(() -> {
            if (polling) {
                return;
            }
            polling = true;
            schedulePoll();
        });
    }

    private static void schedulePoll() {
        AndroidUtilities.runOnUIThread(() -> {
            pollOnce();
            schedulePoll();
        }, 4000);
    }

    private static void pollOnce() {
        final int account = UserConfig.selectedAccount;
        if (pollInFlight || ApplicationLoader.mainInterfacePaused || SupabaseClient.myId() == 0
                || !UserConfig.getInstance(account).isClientActivated()) {
            return;
        }
        pollInFlight = true;
        Utilities.globalQueue.postRunnable(() -> {
            SupabaseClient.useAccount(account);
            try {
                int remote = maxMessageId();
                int local = MessagesStorage.getInstance(account).getLastPtsValue();
                if (remote > local) {
                    Utilities.stageQueue.postRunnable(() ->
                            MessagesController.getInstance(account).processUpdates(new TLRPC.TL_updatesTooLong(), false));
                }
            } catch (Exception ignore) {
                // offline or token problem: try again on the next tick
            } finally {
                SupabaseClient.clearAccount();
                pollInFlight = false;
            }
        });
    }
}
