package app.showshin.extension.chesscom.logs;

import android.content.Context;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.showshin.extension.chesscom.Features;
import app.showshin.extension.chesscom.settings.Strings;

/**
 * Keeps this app's own logcat entries in a small rotating file, so the lines from before a restart
 * can still be read afterwards. Android shows an app only its own process's entries: no READ_LOGS
 * permission is involved, and nothing else on the phone is captured.
 */
public final class AppLog {
    private static final String FILE = "app-log.txt";
    private static final String OLD_FILE = "app-log.old.txt";
    /** Each file stays this small; the previous one is kept too, so about a megabyte in all. */
    private static final long MAX_BYTES = 512 * 1024;
    /** What the screen shows: a tail a TextView can still draw quickly. */
    private static final int SHOW_CHARS = 60_000;
    /** Safe ceiling for Binder IPC (ClipboardManager & Intent.EXTRA_TEXT) to avoid TransactionTooLargeException. */
    private static final int BINDER_MAX_CHARS = 180_000;
    private static final long FLUSH_INTERVAL_MS = 2_000L;
    private static final String EMPTY =
        "Nothing was recorded yet. Play a game or open a review, then come back.";

    /** threadtime: "MM-DD hh:mm:ss.mmm pid tid level tag: message". */
    private static final Pattern ENTRY =
        Pattern.compile("^\\S+\\s+\\S+\\s+\\S+\\s+[VDIWEFA]\\s+(.*?)\\s*:\\s?(.*)$");
    /**
     * Per-frame and window plumbing: a Compose screen writes these on every frame, and they fill
     * the tail before anyone can reach the settings screen. The app's own tags, crashes included,
     * never use these names.
     */
    private static final Set<String> NOISY_TAGS = new HashSet<>(Arrays.asList(
        "View", "BLASTBufferQueue", "BLASTBufferQueue_Java", "BufferQueueConsumer", "HWUI",
        "InputTransport", "InsetsController", "InsetsSourceConsumer", "ViewRootImpl", "DecorView",
        "ScrollView", "NativeCustomFrequencyManager", "libMEOW", "WindowOnBackDispatcher",
        "ActivityThread", "SurfaceTexture"
    ));

    /** True for the frame-rate and window chatter that buries the useful lines. */
    private static boolean noisy(String line) {
        Matcher entry = ENTRY.matcher(line);
        if (!entry.matches()) return false;
        String tag = entry.group(1);
        if (tag.startsWith("VRI[")) return true;
        if (NOISY_TAGS.contains(tag)) return true;
        return entry.group(2).contains("setRequestedFrameRate");
    }

    private static Context context;
    private static Thread thread;
    private static final Object WRITE_LOCK = new Object();
    private static BufferedOutputStream activeOut;
    private static volatile boolean reopenRequested;
    /** The first run dumps what is already buffered; later runs follow from the last line. */
    private static boolean firstBuffer = true;

    private AppLog() {}

    /** Called from MainApplication.onCreate; does nothing unless the patch is in and the row is on. */
    public static void install(Context app) {
        if (app == null || !Features.logsPatched()) return;
        if (!Features.isEnabled(Features.LOGS)) return;
        if (thread != null) return;
        context = app.getApplicationContext();
        thread = new Thread(AppLog::follow, "morphe-app-logs");
        thread.setDaemon(true);
        thread.start();
    }

    /** Reads logcat into the file, following it for as long as the app lives. */
    private static void follow() {
        while (!Thread.currentThread().isInterrupted()) {
            Process process = null;
            try {
                process = start();
                BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
                try {
                    File file = file();
                    BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(file, true), 8192);
                    synchronized (WRITE_LOCK) { activeOut = out; }
                    long written = file.length();
                    long lastFlush = System.currentTimeMillis();
                    try {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (noisy(line)) continue;
                            byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
                            synchronized (WRITE_LOCK) {
                                if (reopenRequested) {
                                    reopenRequested = false;
                                    closeQuietly(out);
                                    out = new BufferedOutputStream(new FileOutputStream(file(), true), 8192);
                                    activeOut = out;
                                    written = file().length();
                                }
                                out.write(bytes);
                                written += bytes.length;
                                long now = System.currentTimeMillis();
                                if (now - lastFlush >= FLUSH_INTERVAL_MS) {
                                    out.flush();
                                    lastFlush = now;
                                }
                                if (written > MAX_BYTES) {
                                    out.flush();
                                    out.close();
                                    out = rotate();
                                    activeOut = out;
                                    written = 0;
                                    lastFlush = now;
                                }
                            }
                        }
                    } finally {
                        synchronized (WRITE_LOCK) {
                            if (activeOut == out) activeOut = null;
                            try { out.flush(); } catch (Throwable ignored) {}
                            closeQuietly(out);
                        }
                    }
                } finally {
                    closeQuietly(reader);
                }
            } catch (Throwable throwable) {
                // logcat may be missing on this build: the screen says so instead of crashing.
            } finally {
                if (process != null) process.destroy();
            }
            try {
                Thread.sleep(5000);
            } catch (InterruptedException stop) {
                return;
            }
        }
    }

    /** Starts logcat; some ROMs only expose the binary by its full path. */
    private static Process start() throws IOException {
        try {
            return logcat("logcat");
        } catch (IOException missing) {
            return logcat("/system/bin/logcat");
        }
    }

    private static Process logcat(String binary) throws IOException {
        ProcessBuilder builder = firstBuffer
            ? new ProcessBuilder(binary, "-v", "threadtime")
            : new ProcessBuilder(binary, "-v", "threadtime", "-T", "1");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        firstBuffer = false;
        return process;
    }

    /** The file for this run; the previous one becomes app-log.old.txt. */
    private static BufferedOutputStream rotate() throws IOException {
        File file = file();
        File old = new File(context.getFilesDir(), OLD_FILE);
        old.delete();
        file.renameTo(old);
        return new BufferedOutputStream(new FileOutputStream(file, false), 8192);
    }

    private static void flushActive() {
        synchronized (WRITE_LOCK) {
            if (activeOut != null) {
                try { activeOut.flush(); } catch (Throwable ignored) {}
            }
        }
    }

    /** Caps a log payload to a Binder-safe tail for ClipboardManager or Intent.EXTRA_TEXT. */
    public static String clipSafe(String value) {
        if (value == null || value.length() <= BINDER_MAX_CHARS) return value == null ? "" : value;
        String tail = value.substring(value.length() - BINDER_MAX_CHARS);
        int nl = tail.indexOf('\n');
        if (nl >= 0 && nl + 1 < tail.length()) tail = tail.substring(nl + 1);
        return "...(trimmed for Android clipboard/share limit; full log uploaded when reporting)...\n" + tail;
    }

    /**
     * Full stored log across both rotating files (up to ~1 MB), oldest first. Falls back to a
     * live {@code logcat -d -t 800} snapshot of this process if no file has been recorded yet.
     */
    public static String full() {
        flushActive();
        StringBuilder sb = new StringBuilder();
        if (context != null) {
            appendFile(sb, new File(context.getFilesDir(), OLD_FILE));
            appendFile(sb, file());
        }
        if (sb.length() > 0) return sb.toString().trim();
        return dumpLiveLogcat(800);
    }

    /**
     * Uploads the full diagnostic log (up to ~1 MB, never truncated) to a zero-auth paste service
     * with automatic fallback (paste.rs → paste.c-net.org → dpaste.org) and returns the public
     * URL, or null when offline. Must run off the main thread.
     */
    public static String uploadFullLog(String payload) {
        if (payload == null || payload.trim().isEmpty()) return null;
        byte[] raw = payload.getBytes(StandardCharsets.UTF_8);
        String url = postRaw("https://paste.rs/", raw);
        if (url != null) return url;
        url = postRaw("https://paste.c-net.org/", raw);
        if (url != null) return url;
        return postDpaste(payload);
    }

    private static String postRaw(String endpoint, byte[] bytes) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(25_000);
            conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            conn.setRequestProperty("User-Agent", "ShowshinPatches/1.0 (Android)");
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
            int code = conn.getResponseCode();
            if (code == 200 || code == 201 || code == 206) {
                String resp = readAll(conn.getInputStream()).trim();
                if (resp.startsWith("https://") || resp.startsWith("http://")) return resp;
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static String postDpaste(String payload) {
        HttpURLConnection conn = null;
        try {
            byte[] form = ("content=" + URLEncoder.encode(payload, "UTF-8")
                + "&format=url&expires=2592000").getBytes(StandardCharsets.UTF_8);
            conn = (HttpURLConnection) new URL("https://dpaste.org/api/").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(25_000);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setRequestProperty("User-Agent", "ShowshinPatches/1.0 (Android)");
            conn.setFixedLengthStreamingMode(form.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(form);
            }
            int code = conn.getResponseCode();
            if (code == 200 || code == 201) {
                String resp = readAll(conn.getInputStream()).trim();
                if (resp.startsWith("https://") || resp.startsWith("http://")) return resp;
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static String readAll(java.io.InputStream in) throws IOException {
        try (java.io.InputStream s = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = s.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void appendFile(StringBuilder sb, File f) {
        if (f == null || !f.isFile() || f.length() == 0) return;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(f.length(), MAX_BYTES + 1024));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            sb.append(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(in);
        }
    }

    private static String dumpLiveLogcat(int lines) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", String.valueOf(lines));
            pb.redirectErrorStream(true);
            process = pb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (noisy(line)) continue;
                    out.append(line).append('\n');
                }
            }
            return out.toString().trim();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (process != null) process.destroy();
        }
    }

    /** The newest lines kept on this phone, oldest first, or a note when there are none yet. */
    public static String text() {
        if (context == null) return Strings.t(EMPTY);
        flushActive();
        try {
            StringBuilder kept = new StringBuilder();
            kept.append(tail(new File(context.getFilesDir(), OLD_FILE), SHOW_CHARS / 6));
            kept.append(tail(file(), SHOW_CHARS));
            String text = kept.toString();
            if (text.trim().isEmpty()) return Strings.t(EMPTY);
            if (text.length() > SHOW_CHARS) {
                text = text.substring(text.length() - SHOW_CHARS);
                int firstLine = text.indexOf('\n');
                if (firstLine >= 0 && firstLine + 1 < text.length()) text = text.substring(firstLine + 1);
            }
            return text;
        } catch (Throwable throwable) {
            return "The log could not be read: " + throwable;
        }
    }

    /** How much is kept, for the settings row. */
    public static String describe() {
        if (context == null) return Strings.t("Nothing yet.");
        flushActive();
        try {
            long size = file().length() + new File(context.getFilesDir(), OLD_FILE).length();
            if (size <= 0) return Strings.t("Nothing yet.");
            return (size + 1023) / 1024 + " KB / " + (MAX_BYTES * 2) / (1024 * 1024) + " MB " + Strings.t("kept");
        } catch (Throwable throwable) {
            return Strings.t("Unknown.");
        }
    }

    public static void clear() {
        if (context == null) return;
        synchronized (WRITE_LOCK) {
            reopenRequested = true;
            file().delete();
            new File(context.getFilesDir(), OLD_FILE).delete();
        }
    }

    private static File file() {
        return new File(context.getFilesDir(), FILE);
    }

    /** The last [maxChars] characters of the file, starting on a whole line. */
    private static String tail(File file, int maxChars) {
        if (file == null || !file.isFile() || file.length() == 0) return "";
        FileInputStream in = null;
        try {
            long length = file.length();
            long start = Math.max(0, length - (long) maxChars * 4);
            in = new FileInputStream(file);
            long remaining = start;
            while (remaining > 0) {
                long skipped = in.skip(remaining);
                if (skipped <= 0) break;
                remaining -= skipped;
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
            String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            if (start > 0) {
                int firstLine = text.indexOf('\n');
                if (firstLine >= 0) text = text.substring(firstLine + 1);
            }
            if (text.length() > maxChars) {
                text = text.substring(text.length() - maxChars);
                int firstLine = text.indexOf('\n');
                if (firstLine >= 0 && firstLine + 1 < text.length()) text = text.substring(firstLine + 1);
            }
            return text;
        } catch (Throwable throwable) {
            return "";
        } finally {
            closeQuietly(in);
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Nothing left to do about it.
        }
    }
}
