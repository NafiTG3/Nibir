package org.telegram.messenger;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Small persistent log for finding problems. Errors, warnings and crashes are always saved
 * (about 256 KB at most). "Detailed logging" also records every server request.
 * The file can be exported from Settings, Logs. Passwords and tokens are never written here.
 */
public class AppLog {

    private static final long MAX_BYTES = 512 * 1024;
    private static final long KEEP_BYTES = 256 * 1024;
    private static final Object LOCK = new Object();
    private static final SimpleDateFormat FORMAT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
    private static final Set<String> SEEN = new HashSet<>();

    private static File file;
    private static boolean initialized;
    private static volatile boolean detailed;

    // ------------------------------------------------------------------ writing

    public static void e(String tag, String message, Throwable t) {
        write("ERROR", tag, message, t);
    }

    public static void w(String tag, String message) {
        write("WARN", tag, message, null);
    }

    /** Only recorded while "Detailed logging" is switched on. */
    public static void d(String tag, String message) {
        if (detailed) {
            write("DEBUG", tag, message, null);
        }
    }

    /** Writes a warning only the first time this key is seen in this app session. */
    public static void once(String tag, String key, String message) {
        synchronized (SEEN) {
            if (!SEEN.add(tag + "/" + key)) {
                return;
            }
        }
        write("WARN", tag, message, null);
    }

    public static boolean isDetailed() {
        ensureInit();
        return detailed;
    }

    public static void setDetailed(boolean value) {
        ensureInit();
        detailed = value;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null) {
            ctx.getSharedPreferences("app_log", Context.MODE_PRIVATE).edit().putBoolean("detailed", value).apply();
        }
        write("INFO", "app", "Detailed logging " + (value ? "ON" : "OFF"), null);
    }

    /** Removes long digit sequences (phone numbers) before text goes into the log. */
    public static String mask(String text) {
        return text == null ? "" : text.replaceAll("\\d{7,}", "<number>");
    }

    private static void ensureInit() {
        if (initialized) {
            return;
        }
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return;
        }
        synchronized (LOCK) {
            if (initialized) {
                return;
            }
            File dir = new File(ctx.getFilesDir(), "logs");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            file = new File(dir, "nibir-log.txt");
            detailed = ctx.getSharedPreferences("app_log", Context.MODE_PRIVATE).getBoolean("detailed", false);
            initialized = true;
        }
        installCrashHandler();
        write("INFO", "app", "---- app started, version " + appVersion() + " ----", null);
    }

    private static void installCrashHandler() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
            try {
                write("FATAL", "crash", "Uncaught exception in thread " + thread.getName(), ex);
            } catch (Throwable ignore) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, ex);
            }
        });
    }

    private static void write(String level, String tag, String message, Throwable t) {
        ensureInit();
        if (file == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        synchronized (FORMAT) {
            sb.append(FORMAT.format(new Date()));
        }
        sb.append(' ').append(level).append(' ').append(tag).append(" [").append(Thread.currentThread().getName()).append("] ");
        if (message != null) {
            sb.append(message);
        }
        sb.append('\n');
        if (t != null) {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            sb.append(sw);
        }
        append(sb.toString());
    }

    private static void append(String text) {
        synchronized (LOCK) {
            try {
                if (file.length() > MAX_BYTES) {
                    trim();
                }
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignore) {
                // logging must never crash the app
            }
        }
    }

    private static void trim() throws IOException {
        long length = file.length();
        long start = Math.max(0, length - KEEP_BYTES);
        byte[] buffer = new byte[(int) (length - start)];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(start);
            raf.readFully(buffer);
        }
        int from = 0;
        while (from < buffer.length && buffer[from] != '\n') {
            from++;
        }
        from = Math.min(from + 1, buffer.length);
        try (FileOutputStream out = new FileOutputStream(file, false)) {
            out.write("... older entries removed ...\n".getBytes(StandardCharsets.UTF_8));
            out.write(buffer, from, buffer.length - from);
        }
    }

    // ------------------------------------------------------------------ reading and exporting

    private static String readAll() {
        ensureInit();
        if (file == null || !file.exists()) {
            return "";
        }
        synchronized (LOCK) {
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                byte[] data = new byte[(int) file.length()];
                int read = 0;
                while (read < data.length) {
                    int n = in.read(data, read, data.length - read);
                    if (n < 0) {
                        break;
                    }
                    read += n;
                }
                return new String(data, 0, read, StandardCharsets.UTF_8);
            } catch (Throwable e) {
                return "";
            }
        }
    }

    /** The newest part of the log, for showing on screen. */
    public static String tail(int maxChars) {
        String all = readAll();
        return all.length() <= maxChars ? all : all.substring(all.length() - maxChars);
    }

    public static void clear() {
        ensureInit();
        if (file == null) {
            return;
        }
        synchronized (LOCK) {
            try (FileOutputStream out = new FileOutputStream(file, false)) {
                out.write(new byte[0]);
            } catch (Throwable ignore) {
            }
        }
        write("INFO", "app", "Log cleared", null);
    }

    /** Version name and code of the installed app, read from the package info. */
    private static String appVersion() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            android.content.pm.PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return info.versionName + " (code " + code + ")";
        } catch (Throwable e) {
            return String.valueOf(BuildVars.BUILD_VERSION_STRING);
        }
    }

    /** Builds the file that is shared: a short device header, then the whole log. */
    public static File exportFile() throws IOException {
        ensureInit();
        File out = new File(file.getParentFile(), "nibir-log-export.txt");
        StringBuilder h = new StringBuilder();
        h.append("App log export\n");
        h.append("Exported: ").append(new Date()).append('\n');
        h.append("App version: ").append(appVersion()).append('\n');
        h.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        h.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        h.append("Server configured: ").append(SupabaseClient.isConfigured() ? "yes" : "no").append('\n');
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated() || SupabaseClient.hasSession(a)) {
                h.append("Account ").append(a).append(": signed in=").append(UserConfig.getInstance(a).isClientActivated())
                        .append(", server session=").append(SupabaseClient.hasSession(a)).append('\n');
            }
        }
        h.append("Detailed logging: ").append(detailed ? "on" : "off").append("\n\n");
        try (FileOutputStream stream = new FileOutputStream(out, false)) {
            stream.write(h.toString().getBytes(StandardCharsets.UTF_8));
            stream.write(readAll().getBytes(StandardCharsets.UTF_8));
        }
        return out;
    }
}
