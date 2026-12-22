package org.telegram.messenger;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.RequestDelegateTimestamp;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;

import java.io.IOException;
import java.net.URLEncoder;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Replaces Telegram's MTProto transport. ConnectionsManager hands every request to handle();
 * the supported ones are answered from Supabase with the same TL objects the UI already expects,
 * everything else gets a plain RPC error. Phase 2 scope: 1:1 text chats.
 */
public class SupabaseTransport {

    private static final int MAX_ROWS = 1000;
    private static final int SEQ = 1;

    private static class RpcError extends Exception {
        final int code;

        RpcError(int code, String text) {
            super(text);
            this.code = code;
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
            try {
                response = dispatch(account, req);
            } catch (RpcError e) {
                error = error(e.code, e.getMessage());
            } catch (SupabaseClient.ApiException e) {
                error = error(401, "SUPABASE_" + e.getMessage());
            } catch (IOException e) {
                error = error(500, "NETWORK_ERROR");
            } catch (Exception e) {
                FileLog.e(e);
                error = error(500, "INTERNAL_ERROR");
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
            return readHistory(account, me, (TLRPC.TL_messages_readHistory) req);
        } else if (req instanceof TLRPC.TL_updates_getState) {
            return getState(me);
        } else if (req instanceof TLRPC.TL_updates_getDifference) {
            return getDifference(me, (TLRPC.TL_updates_getDifference) req);
        } else if (req instanceof TLRPC.TL_contacts_search) {
            return search(me, (TLRPC.TL_contacts_search) req);
        } else if (req instanceof TL_account.checkUsername) {
            return checkUsername(me, ((TL_account.checkUsername) req).username);
        } else if (req instanceof TL_account.updateUsername) {
            return updateUsername(((TL_account.updateUsername) req).username);
        }
        throw new RpcError(400, "METHOD_NOT_SUPPORTED");
    }

    // ------------------------------------------------------------------ requests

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

        JSONArray rows = SupabaseClient.restArray("/rest/v1/messages?select=id,sender_id,receiver_id,text,created_at"
                + "&or=(sender_id.eq." + me + ",receiver_id.eq." + me + ")&order=id.desc&limit=" + MAX_ROWS);

        LinkedHashMap<Long, JSONObject> lastByPeer = new LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject m = rows.getJSONObject(i);
            long peer = peerOf(m, me);
            if (!lastByPeer.containsKey(peer)) {
                lastByPeer.put(peer, m);
            }
        }
        if (lastByPeer.isEmpty()) {
            return res;
        }

        Map<Long, Integer> readInbox = new HashMap<>();   // how far I read each peer
        Map<Long, Integer> readOutbox = new HashMap<>();  // how far each peer read me
        loadReadState(me, readInbox, readOutbox);

        Map<Long, Integer> unread = new HashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject m = rows.getJSONObject(i);
            if (m.getLong("receiver_id") == me && m.getLong("sender_id") != me) {
                long peer = m.getLong("sender_id");
                Integer read = readInbox.get(peer);
                if (m.getInt("id") > (read == null ? 0 : read)) {
                    Integer c = unread.get(peer);
                    unread.put(peer, c == null ? 1 : c + 1);
                }
            }
        }

        for (Map.Entry<Long, JSONObject> e : lastByPeer.entrySet()) {
            long peer = e.getKey();
            JSONObject m = e.getValue();
            Integer in = readInbox.get(peer);
            Integer out = readOutbox.get(peer);
            TLRPC.Message msg = buildMessage(m, me, in == null ? 0 : in, out == null ? 0 : out);

            TLRPC.TL_dialog d = new TLRPC.TL_dialog();
            d.peer = peerUser(peer);
            d.top_message = m.getInt("id");
            d.read_inbox_max_id = in == null ? 0 : in;
            d.read_outbox_max_id = out == null ? 0 : out;
            Integer u = unread.get(peer);
            d.unread_count = u == null ? 0 : u;
            d.notify_settings = new TLRPC.TL_peerNotifySettings();
            res.dialogs.add(d);
            res.messages.add(msg);
        }

        Set<Long> ids = new HashSet<>(lastByPeer.keySet());
        ids.add(me);
        res.users.addAll(loadUsers(ids, me));
        return res;
    }

    private static TLObject getHistory(long me, TLRPC.TL_messages_getHistory req) throws Exception {
        long peer = peerId(req.peer, me);
        int limit = Math.max(1, Math.min(req.limit <= 0 ? 20 : req.limit, 100));

        String pair = "or=(and(sender_id.eq." + me + ",receiver_id.eq." + peer + "),and(sender_id.eq." + peer + ",receiver_id.eq." + me + "))";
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
        JSONArray rows = SupabaseClient.restArray("/rest/v1/messages?select=id,sender_id,receiver_id,text,created_at&" + pair
                + filter + "&order=id." + (ascending ? "asc" : "desc") + "&limit=" + limit);

        Map<Long, Integer> readInbox = new HashMap<>();
        Map<Long, Integer> readOutbox = new HashMap<>();
        loadReadState(me, readInbox, readOutbox);
        Integer in = readInbox.get(peer);
        Integer out = readOutbox.get(peer);

        TLRPC.TL_messages_messages res = new TLRPC.TL_messages_messages();
        res.messages = new ArrayList<>();
        res.chats = new ArrayList<>();
        res.users = new ArrayList<>();
        ArrayList<TLRPC.Message> list = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            list.add(buildMessage(rows.getJSONObject(i), me, in == null ? 0 : in, out == null ? 0 : out));
        }
        if (ascending) {
            java.util.Collections.reverse(list);   // the app always expects newest first
        }
        res.messages.addAll(list);

        Set<Long> ids = new HashSet<>();
        ids.add(me);
        ids.add(peer);
        res.users.addAll(loadUsers(ids, me));
        return res;
    }

    private static TLObject sendMessage(long me, TLRPC.TL_messages_sendMessage req) throws Exception {
        long peer = peerId(req.peer, me);
        String text = req.message == null ? "" : req.message;
        if (text.trim().isEmpty()) {
            throw new RpcError(400, "MESSAGE_EMPTY");
        }
        if (text.length() > 4096) {
            throw new RpcError(400, "MESSAGE_TOO_LONG");
        }
        JSONObject body = new JSONObject();
        body.put("sender_id", me);
        body.put("receiver_id", peer);
        body.put("text", text);
        SupabaseClient.Response r = SupabaseClient.rest("POST", "/rest/v1/messages", body.toString(), "return=representation");
        if (r.code < 200 || r.code >= 300) {
            throw new RpcError(400, "PEER_ID_INVALID");
        }
        JSONObject row = new JSONArray(r.body).getJSONObject(0);

        TLRPC.TL_updateShortSentMessage res = new TLRPC.TL_updateShortSentMessage();
        res.out = true;
        res.id = row.getInt("id");
        res.pts = res.id;
        res.pts_count = 1;
        res.date = (int) parseDate(row.getString("created_at"));
        res.entities = new ArrayList<>();
        return res;
    }

    private static TLObject readHistory(int account, long me, TLRPC.TL_messages_readHistory req) throws Exception {
        long peer = peerId(req.peer, me);
        if (req.max_id > 0) {
            JSONArray arr = new JSONArray();
            JSONObject o = new JSONObject();
            o.put("owner", me);
            o.put("peer", peer);
            o.put("read_inbox_max_id", req.max_id);
            arr.put(o);
            SupabaseClient.rest("POST", "/rest/v1/read_state?on_conflict=owner,peer", arr.toString(), "resolution=merge-duplicates,return=minimal");
        }
        TLRPC.TL_messages_affectedMessages res = new TLRPC.TL_messages_affectedMessages();
        res.pts = MessagesStorage.getInstance(account).getLastPtsValue();
        res.pts_count = 0;
        return res;
    }

    private static TLObject getState(long me) throws Exception {
        TLRPC.TL_updates_state state = new TLRPC.TL_updates_state();
        state.pts = maxMessageId(me);
        state.qts = 0;
        state.date = (int) (System.currentTimeMillis() / 1000);
        state.seq = SEQ;
        state.unread_count = 0;
        return state;
    }

    private static TLObject getDifference(long me, TLRPC.TL_updates_getDifference req) throws Exception {
        JSONArray rows = SupabaseClient.restArray("/rest/v1/messages?select=id,sender_id,receiver_id,text,created_at"
                + "&or=(sender_id.eq." + me + ",receiver_id.eq." + me + ")&id=gt." + req.pts + "&order=id.asc&limit=" + MAX_ROWS);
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
            long peer = peerOf(m, me);
            Integer in = readInbox.get(peer);
            Integer out = readOutbox.get(peer);
            diff.new_messages.add(buildMessage(m, me, in == null ? 0 : in, out == null ? 0 : out));
            ids.add(peer);
            maxId = Math.max(maxId, m.getInt("id"));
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
        String name = cleanUsername(raw);
        JSONArray rows = SupabaseClient.restArray("/rest/v1/profiles?select=id&username=eq." + URLEncoder.encode(name, "UTF-8") + "&limit=1");
        if (rows.length() == 0 || rows.getJSONObject(0).getLong("id") == me) {
            return new TLRPC.TL_boolTrue();
        }
        return new TLRPC.TL_boolFalse();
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

    private static long peerOf(JSONObject m, long me) throws Exception {
        long sender = m.getLong("sender_id");
        return sender == me ? m.getLong("receiver_id") : sender;
    }

    private static long peerId(TLRPC.InputPeer peer, long me) throws RpcError {
        if (peer instanceof TLRPC.TL_inputPeerSelf) {
            return me;
        }
        if (peer instanceof TLRPC.TL_inputPeerUser && peer.user_id != 0) {
            return peer.user_id;
        }
        throw new RpcError(400, "PEER_ID_INVALID");
    }

    private static TLRPC.TL_peerUser peerUser(long id) {
        TLRPC.TL_peerUser p = new TLRPC.TL_peerUser();
        p.user_id = id;
        return p;
    }

    private static long parseDate(String iso) {
        try {
            return OffsetDateTime.parse(iso).toEpochSecond();
        } catch (Exception e) {
            return System.currentTimeMillis() / 1000;
        }
    }

    private static TLRPC.Message buildMessage(JSONObject m, long me, int readInboxMax, int readOutboxMax) throws Exception {
        long sender = m.getLong("sender_id");
        long receiver = m.getLong("receiver_id");
        int id = m.getInt("id");

        TLRPC.TL_message msg = new TLRPC.TL_message();
        msg.id = id;
        msg.from_id = peerUser(sender);
        msg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        msg.peer_id = peerUser(receiver);   // Telegram convention: peer_id is the recipient, from_id the sender
        msg.date = (int) parseDate(m.getString("created_at"));
        msg.message = m.getString("text");
        msg.out = sender == me;
        msg.unread = msg.out ? id > readOutboxMax : id > readInboxMax;
        msg.media = new TLRPC.TL_messageMediaEmpty();
        msg.dialog_id = sender == me ? receiver : sender;
        return msg;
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
        StringBuilder in = new StringBuilder();
        for (Long id : ids) {
            if (in.length() > 0) {
                in.append(',');
            }
            in.append(id);
        }
        JSONArray rows = SupabaseClient.restArray("/rest/v1/profiles?select=id,phone,first_name,last_name,username&id=in.(" + in + ")");
        for (int i = 0; i < rows.length(); i++) {
            out.add(buildUser(rows.getJSONObject(i), me));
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

    private static int maxMessageId(long me) throws Exception {
        JSONArray rows = SupabaseClient.restArray("/rest/v1/messages?select=id&or=(sender_id.eq." + me + ",receiver_id.eq." + me + ")&order=id.desc&limit=1");
        return rows.length() == 0 ? 0 : rows.getJSONObject(0).getInt("id");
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
            try {
                int remote = maxMessageId(SupabaseClient.myId());
                int local = MessagesStorage.getInstance(account).getLastPtsValue();
                if (remote > local) {
                    Utilities.stageQueue.postRunnable(() ->
                            MessagesController.getInstance(account).processUpdates(new TLRPC.TL_updatesTooLong(), false));
                }
            } catch (Exception ignore) {
                // offline or token problem: try again on the next tick
            } finally {
                pollInFlight = false;
            }
        });
    }
}
