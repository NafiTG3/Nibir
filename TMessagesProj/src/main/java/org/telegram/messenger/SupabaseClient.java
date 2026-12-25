package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Minimal Supabase client (Auth + profiles) using plain HttpURLConnection.
 * Login is "phone number + password". Supabase Auth only supports email/password
 * without extra providers, so the phone number is mapped to an internal email
 * (<digits>@users.nibir.app). No real email, OTP or Google sign-in is involved.
 * Requires "Confirm email" to be OFF in the Supabase dashboard.
 */
public class SupabaseClient {

    /** Telegram's own servers are never contacted while this is false. */
    public static final boolean TELEGRAM_NETWORK_ENABLED = false;

    private static final String EMAIL_DOMAIN = "@users.nibir.app";
    private static final String PREFS = "supabase_session";

    /** Account slot (0..N) the current background thread works for; defaults to the selected account. */
    private static final ThreadLocal<Integer> ACCOUNT = new ThreadLocal<>();

    static void useAccount(int account) {
        ACCOUNT.set(account);
    }

    static void clearAccount() {
        ACCOUNT.remove();
    }

    private static String prefsName(int account) {
        return account == 0 ? PREFS : PREFS + "_" + account;
    }

    public static class Session {
        public long userId;
        public String authId;
        public String phone;
        public String firstName;
        public String lastName;
        public String accessToken;
        public String refreshToken;
        public long expiresAt;
    }

    public interface Callback {
        /** Called on the UI thread. Exactly one of session/error is non-null. */
        void onDone(Session session, String error);
    }

    static class Response {
        int code;
        String body;
    }

    public static String baseUrl() {
        String url = BuildConfig.SUPABASE_URL;
        if (url == null) {
            return "";
        }
        url = url.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    public static boolean isConfigured() {
        return !baseUrl().isEmpty() && BuildConfig.SUPABASE_ANON_KEY != null && !BuildConfig.SUPABASE_ANON_KEY.trim().isEmpty();
    }

    /** Keeps digits only. Returns null if the number is not 7 to 15 digits long. */
    public static String normalizePhone(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            }
        }
        int len = sb.length();
        return len >= 7 && len <= 15 ? sb.toString() : null;
    }

    public static void signUp(int account, String phone, String password, String firstName, String lastName, Callback callback) {
        run(account, callback, () -> authenticate(true, phone, password, firstName, lastName));
    }

    public static void signIn(int account, String phone, String password, Callback callback) {
        run(account, callback, () -> authenticate(false, phone, password, "", ""));
    }

    // ------------------------------------------------------------------ internals

    private interface Work {
        Session run() throws Exception;
    }

    private static void run(int account, Callback callback, Work work) {
        Utilities.globalQueue.postRunnable(() -> {
            Session session = null;
            String error = null;
            useAccount(account);
            try {
                session = work.run();
            } catch (ApiException e) {
                error = e.getMessage();
            } catch (java.io.IOException e) {
                error = "No connection. Check your internet and try again.";
            } catch (Exception e) {
                FileLog.e(e);
                error = "Something went wrong. Please try again.";
            } finally {
                clearAccount();
            }
            final Session s = session;
            final String err = error;
            AndroidUtilities.runOnUIThread(() -> callback.onDone(s, err));
        });
    }

    static class ApiException extends Exception {
        ApiException(String message) {
            super(message);
        }
    }

    private static Session authenticate(boolean signUp, String phone, String password, String firstName, String lastName) throws Exception {
        if (!isConfigured()) {
            throw new ApiException("Server is not configured in this build.");
        }
        String email = phone + EMAIL_DOMAIN;
        JSONObject body = new JSONObject();
        body.put("email", email);
        body.put("password", password);

        Response r;
        if (signUp) {
            JSONObject data = new JSONObject();
            data.put("first_name", firstName);
            data.put("last_name", lastName);
            body.put("data", data);
            r = http("POST", "/auth/v1/signup", body.toString(), null);
        } else {
            r = http("POST", "/auth/v1/token?grant_type=password", body.toString(), null);
        }

        if (r.code < 200 || r.code >= 300) {
            throw new ApiException(friendlyError(r));
        }
        JSONObject json = new JSONObject(r.body);
        String access = json.optString("access_token", "");
        if (access.isEmpty()) {
            // Signup succeeded but Supabase did not return a session: email confirmation is on.
            throw new ApiException("Server setup problem: turn off \"Confirm email\" in Supabase Auth settings.");
        }
        JSONObject user = json.getJSONObject("user");

        Session session = new Session();
        session.authId = user.getString("id");
        session.accessToken = access;
        session.refreshToken = json.optString("refresh_token", "");
        session.expiresAt = json.optLong("expires_at", System.currentTimeMillis() / 1000 + 3000);
        loadProfile(session);
        saveSession(session);
        return session;
    }

    private static void loadProfile(Session session) throws Exception {
        String path = "/rest/v1/profiles?select=id,phone,first_name,last_name&auth_id=eq." + session.authId;
        Response r = http("GET", path, null, session.accessToken);
        if (r.code < 200 || r.code >= 300) {
            throw new ApiException("Could not load your profile. Did you run supabase/001_init.sql?");
        }
        JSONArray arr = new JSONArray(r.body);
        if (arr.length() == 0) {
            throw new ApiException("Profile not found. Did you run supabase/001_init.sql?");
        }
        JSONObject p = arr.getJSONObject(0);
        session.userId = p.getLong("id");
        session.phone = p.optString("phone", "");
        session.firstName = p.optString("first_name", "");
        session.lastName = p.optString("last_name", "");
    }

    private static String friendlyError(Response r) {
        String text = r.body == null ? "" : r.body;
        String code = "";
        String msg = "";
        try {
            JSONObject o = new JSONObject(text);
            code = o.optString("error_code", o.optString("error", ""));
            msg = o.optString("msg", o.optString("error_description", o.optString("message", "")));
        } catch (Exception ignore) {
        }
        String lower = (code + " " + msg).toLowerCase();
        if (lower.contains("invalid_credentials") || lower.contains("invalid login")) {
            return "Wrong number or password.";
        }
        if (lower.contains("already") && lower.contains("regist") || lower.contains("user_already_exists")) {
            return "This number is already registered. Please sign in.";
        }
        if (lower.contains("weak_password") || lower.contains("password")) {
            return msg.isEmpty() ? "Password is too weak." : msg;
        }
        if (lower.contains("over_request_rate_limit") || lower.contains("rate limit") || r.code == 429) {
            return "Too many attempts. Please wait a moment and try again.";
        }
        if (r.code == 401 || r.code == 403) {
            return "Server rejected the app key. Check SUPABASE_ANON_KEY in the build.";
        }
        return msg.isEmpty() ? "Request failed (" + r.code + ")." : msg;
    }

    static Response http(String method, String path, String body, String bearer) throws Exception {
        return http(method, path, body, bearer, null);
    }

    static Response http(String method, String path, String body, String bearer, String prefer) throws Exception {
        final long startedAt = System.currentTimeMillis();
        HttpURLConnection c = (HttpURLConnection) new URL(baseUrl() + path).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(20000);
            c.setReadTimeout(20000);
            c.setRequestProperty("apikey", BuildConfig.SUPABASE_ANON_KEY.trim());
            c.setRequestProperty("Authorization", "Bearer " + (bearer != null ? bearer : BuildConfig.SUPABASE_ANON_KEY.trim()));
            c.setRequestProperty("Accept", "application/json");
            if (prefer != null) {
                c.setRequestProperty("Prefer", prefer);
            }
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = c.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            Response r = new Response();
            r.code = c.getResponseCode();
            InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = is == null ? "" : readAll(is);
            String shortPath = AppLog.mask(path.contains("?") ? path.substring(0, path.indexOf('?')) : path);
            if (r.code >= 400) {
                String snippet = r.body.length() > 240 ? r.body.substring(0, 240) : r.body;
                AppLog.w("http", method + " " + shortPath + " -> " + r.code + " " + AppLog.mask(snippet));
            } else {
                AppLog.d("http", method + " " + shortPath + " -> " + r.code + " (" + (System.currentTimeMillis() - startedAt) + " ms)");
            }
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream is) throws Exception {
        try (InputStream in = is; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void saveSession(Session s) {
        SharedPreferences p = prefs();
        p.edit()
                .putLong("user_id", s.userId)
                .putString("auth_id", s.authId)
                .putString("access_token", s.accessToken)
                .putString("refresh_token", s.refreshToken)
                .putLong("expires_at", s.expiresAt)
                .apply();
    }

    // ------------------------------------------------------------------ signed-in REST access

    private static SharedPreferences prefs() {
        Integer a = ACCOUNT.get();
        return ApplicationLoader.applicationContext.getSharedPreferences(prefsName(a != null ? a : UserConfig.selectedAccount), Context.MODE_PRIVATE);
    }

    /** Supabase profile id of the signed-in user (0 if signed out). Also used as the Telegram user id. */
    public static long myId() {
        return prefs().getLong("user_id", 0);
    }

    /** Returns a valid access token, refreshing it when needed. Blocking: call from a background thread only. */
    static synchronized String validToken() throws Exception {
        SharedPreferences p = prefs();
        String token = p.getString("access_token", "");
        if (token.isEmpty()) {
            throw new ApiException("Not signed in.");
        }
        long exp = p.getLong("expires_at", 0);
        if (System.currentTimeMillis() / 1000 < exp - 60) {
            return token;
        }
        JSONObject body = new JSONObject();
        body.put("refresh_token", p.getString("refresh_token", ""));
        Response r = http("POST", "/auth/v1/token?grant_type=refresh_token", body.toString(), null);
        if (r.code < 200 || r.code >= 300) {
            throw new ApiException("Session expired. Please sign in again.");
        }
        JSONObject json = new JSONObject(r.body);
        String access = json.optString("access_token", "");
        if (access.isEmpty()) {
            throw new ApiException("Session expired. Please sign in again.");
        }
        p.edit()
                .putString("access_token", access)
                .putString("refresh_token", json.optString("refresh_token", p.getString("refresh_token", "")))
                .putLong("expires_at", json.optLong("expires_at", System.currentTimeMillis() / 1000 + 3000))
                .apply();
        return access;
    }

    /** Authenticated PostgREST call. path starts with /rest/v1/... Blocking: background thread only. */
    static Response rest(String method, String path, String body, String prefer) throws Exception {
        return http(method, path, body, validToken(), prefer);
    }

    /** GET returning a JSON array, or throws ApiException on error. */
    static JSONArray restArray(String path) throws Exception {
        Response r = rest("GET", path, null, null);
        if (r.code < 200 || r.code >= 300) {
            throw new ApiException("Server error (" + r.code + "). Did you run supabase/002_messages.sql?");
        }
        return new JSONArray(r.body);
    }

    /** True when this account slot has a saved server login. */
    public static boolean hasSession(int account) {
        return !ApplicationLoader.applicationContext.getSharedPreferences(prefsName(account), Context.MODE_PRIVATE).getString("access_token", "").isEmpty();
    }

    /** Forget the saved login of one account slot (called when the user logs out of it). */
    public static void clearSession(int account) {
        ApplicationLoader.applicationContext.getSharedPreferences(prefsName(account), Context.MODE_PRIVATE).edit().clear().apply();
    }
}
