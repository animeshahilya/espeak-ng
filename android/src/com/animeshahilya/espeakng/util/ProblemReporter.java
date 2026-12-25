/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.util;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.UserManager;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.animeshahilya.espeakng.BuildConfig;
import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.SpeechSynthesis;
import com.animeshahilya.espeakng.ui.VoiceSettings;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Anonymous problem reports, as in Tarang: crashes, freezes, native crashes and
 * failed speech, grouped by its Worker (worker/src/problems.js there) into one
 * GitHub issue per problem.
 *
 * <p>Everything a screen reader says passes through this app, and an
 * exception's message can hold a piece of it. So no message is ever read: a
 * report is the kind of error, where in the code it happened, the app version,
 * the Android version and the phone model. No text, setting, voice name,
 * account, identifier or time.
 *
 * <p>Nothing here runs on the speech path: {@link #error} only notes the
 * problem, and a background thread stores and sends it a minute later. The
 * queue is a small file in device-protected storage, so a crash survives into
 * the next start. Release builds with an address to send to
 * (local.properties {@code problems.url}) only, and only while the switch in
 * Backup and about is on.
 */
public final class ProblemReporter {
    private static final String TAG = "ProblemReporter";
    private static final String APP = "com.animeshahilya.espeakng.";
    private static final String QUEUE_FILE = "problem_reports.json";
    /** Android 8 to 11: where jni/crashNote.c writes a native crash. */
    private static final String NATIVE_NOTE = "native_crash.txt";
    /** When the exits already looked at ended (device-local; not backed up). */
    public static final String PREF_EXITS_SEEN = "problem_exits_seen";
    static final int MAX_QUEUE = 20;
    private static final int MAX_FRAMES = 60;
    /** The Worker refuses a body over 48 KB. */
    static final int MAX_SEND_BYTES = 40_000;
    private static final long QUIET_MS = 60_000;
    private static final long AFTER_START_MS = 20_000;
    private static final long CRASH_LOOP_SEND_MS = 3_000;

    private static final Object LOCK = new Object();
    /** Problems waiting, by kind|area|title; null until read. */
    private static Map<String, JSONObject> sQueue;
    private static boolean sScheduled;

    private ProblemReporter() {
    }

    /** Whether this build can report at all: the settings switch is hidden where it cannot. */
    public static boolean isAvailable() {
        return !BuildConfig.DEBUG && !BuildConfig.PROBLEMS_URL.isEmpty();
    }

    private static boolean isOn() {
        final Context storage = EspeakApp.getStorageContext();
        return isAvailable() && storage != null && TolerantPreferences.of(EspeakApp.prefs(storage))
                .getBoolean(VoiceSettings.PREF_PROBLEM_REPORTS, true);
    }

    /** At process start: catches crashes from here on (always handed on), and looks at how earlier runs ended. */
    public static void install(Context appContext) {
        if (!isAvailable()) {
            return;
        }
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                if (isOn()) {
                    add("crash", areaOf(error), titleOf(error), traceOf(error));
                    save(); // now: the process is about to end
                }
            } catch (Throwable ignored) {
                // Even out of memory: the crash must still reach the system's handler.
            }
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
        new Handler(Looper.getMainLooper()).postDelayed(() -> EspeakApp.runAsync(() -> {
            if (!isOn()) {
                clear();
                return;
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    readExits(appContext);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Earlier exits not readable", e);
            }
            send(appContext);
        }), AFTER_START_MS);
    }

    /**
     * Right after the native library loads, before anything of it runs. Android 12
     * and newer describe a native crash themselves ({@link #readExits}); before
     * that the library leaves a note, read here at the next start.
     */
    public static void watchNative() {
        if (!isOn()) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            final File note = new File(EspeakApp.getStorageContext().getFilesDir(), NATIVE_NOTE);
            try {
                if (note.length() > 0) {
                    final NativeCrash crash = NativeCrash.ofNote(FileUtils.readText(note));
                    add("native", crash.area(), crash.title(), crash.trace());
                    save(); // the note is emptied next
                }
            } catch (IOException e) {
                Log.w(TAG, "Native crash note not readable", e);
            }
            SpeechSynthesis.nativeNoteCrashes(note.getPath());
        }
        if (isCrashLoop()) {
            // It may crash again before the usual time to send: send first. Speech waits, but it has none now.
            final Thread sender = new Thread(() -> send(EspeakApp.getStorageContext()), "ProblemReporter");
            sender.start();
            try {
                sender.join(CRASH_LOOP_SEND_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The same crash twice with nothing sent between: the app does not live long enough to send. */
    private static boolean isCrashLoop() {
        synchronized (LOCK) {
            for (JSONObject p : queue().values()) {
                if (p.optInt("count") > 1 && ("crash".equals(p.optString("kind")) || "native".equals(p.optString("kind")))) {
                    return true;
                }
            }
            return false;
        }
    }

    /** A failure the user could hear or see. Cheap, so speech may call it; network trouble is not one. */
    public static void error(Throwable error) {
        if (!isOn() || isExpected(error)) {
            return;
        }
        EspeakApp.runAsync(() -> {
            add("error", areaOf(error), titleOf(error), traceOf(error));
            synchronized (LOCK) {
                if (sScheduled) {
                    return; // a failing voice fails on every phrase: counted, and stored with the rest
                }
                sScheduled = true;
            }
            save();
            new Handler(Looper.getMainLooper()).postDelayed(() -> EspeakApp.runAsync(() -> {
                synchronized (LOCK) {
                    sScheduled = false;
                }
                save();
                send(EspeakApp.getStorageContext());
            }), QUIET_MS);
        });
    }

    /** The settings switch was turned off: what waits is deleted, not sent. */
    public static void clear() {
        synchronized (LOCK) {
            sQueue = new LinkedHashMap<>();
            //noinspection ResultOfMethodCallIgnored
            file().delete();
            //noinspection ResultOfMethodCallIgnored
            new File(EspeakApp.getStorageContext().getFilesDir(), NATIVE_NOTE).delete();
        }
    }

    // What a report says: names from the code, never a message

    static boolean isExpected(Throwable error) {
        for (Throwable t : chain(error)) {
            if (t instanceof IOException || t instanceof InterruptedException
                    || t instanceof java.util.concurrent.CancellationException) {
                return true;
            }
        }
        return false;
    }

    /** The error and its causes, the first one last. */
    private static List<Throwable> chain(Throwable error) {
        final List<Throwable> out = new ArrayList<>();
        for (Throwable t = error; t != null && out.size() < 10 && !out.contains(t); t = t.getCause()) {
            out.add(t);
        }
        return out;
    }

    private static StackTraceElement ownFrame(Throwable t) {
        for (StackTraceElement f : t.getStackTrace()) {
            if (f.getClassName().startsWith(APP)) {
                return f;
            }
        }
        return null;
    }

    /** "IllegalStateException in PiperEngine.render": where it really went wrong, if that is our code. */
    static String titleOf(Throwable error) {
        final List<Throwable> chain = chain(error);
        final Throwable root = chain.get(chain.size() - 1);
        StackTraceElement at = ownFrame(root);
        for (int i = chain.size() - 1; at == null && i >= 0; i--) {
            at = ownFrame(chain.get(i));
        }
        if (at == null && root.getStackTrace().length > 0) {
            at = root.getStackTrace()[0];
        }
        final String name = root.getClass().getName();
        return name.substring(name.lastIndexOf('.') + 1) + (at == null ? "" : " in " + shortName(at.getClassName(), at.getMethodName()));
    }

    private static String shortName(String className, String method) {
        final String name = className.substring(className.lastIndexOf('.') + 1);
        final int inner = name.indexOf('$');
        return (inner > 0 ? name.substring(0, inner) : name) + "." + method;
    }

    /** A stack trace without its messages. */
    static String traceOf(Throwable error) {
        final StringBuilder out = new StringBuilder();
        for (Throwable t : chain(error)) {
            out.append(out.length() == 0 ? "" : "\nCaused by: ").append(t.getClass().getName());
            final StackTraceElement[] frames = t.getStackTrace();
            for (int i = 0; i < Math.min(frames.length, MAX_FRAMES); i++) {
                final StackTraceElement f = frames[i];
                out.append("\n\tat ").append(f.getClassName()).append('.').append(f.getMethodName()).append('(')
                        .append(f.isNativeMethod() ? "Native Method" : f.getFileName() == null ? "Unknown Source"
                                : f.getLineNumber() < 0 ? f.getFileName() : f.getFileName() + ":" + f.getLineNumber())
                        .append(')');
            }
        }
        return out.toString();
    }

    static String areaOf(Throwable error) {
        final List<Throwable> chain = chain(error);
        for (int i = chain.size() - 1; i >= 0; i--) {
            final StackTraceElement f = ownFrame(chain.get(i));
            if (f != null) {
                return areaOfClass(f.getClassName());
            }
        }
        return "app";
    }

    static String areaOfClass(String className) {
        final String name = className.startsWith(APP) ? className.substring(APP.length()) : "";
        return name.startsWith("piper.") ? "natural"
                : name.startsWith("text.") ? "text"
                : name.startsWith("ui.") || name.startsWith("TtsSettings") ? "settings"
                : name.startsWith("tts.") || name.startsWith("TtsService") || name.startsWith("SpeechSynthesis") ? "speech"
                : "app";
    }

    /** Freezes and native crashes since the last look: only Android knows of them. */
    @RequiresApi(Build.VERSION_CODES.R)
    private static void readExits(Context context) {
        final SharedPreferences prefs = TolerantPreferences.of(EspeakApp.prefs(context));
        final long seen = prefs.getLong(PREF_EXITS_SEEN, 0);
        long last = Math.max(seen, 1);
        for (ApplicationExitInfo exit : context.getSystemService(ActivityManager.class)
                .getHistoricalProcessExitReasons(null, 0, 16)) {
            last = Math.max(last, exit.getTimestamp());
            if (seen == 0 || exit.getTimestamp() <= seen) {
                continue; // at the first look, what is there is not news
            }
            final int reason = exit.getReason();
            if (reason != ApplicationExitInfo.REASON_ANR && (reason != ApplicationExitInfo.REASON_CRASH_NATIVE
                    || Build.VERSION.SDK_INT < Build.VERSION_CODES.S)) { // Android 11 only counts them: watchNative
                continue;
            }
            try (InputStream in = exit.getTraceInputStream()) {
                if (reason == ApplicationExitInfo.REASON_ANR) {
                    addFreeze(in == null ? new ArrayList<>() : mainThread(in));
                } else {
                    final NativeCrash crash = in == null ? new NativeCrash() : NativeCrash.read(readUpTo(in, 8 * 1024 * 1024));
                    add("native", crash.area(), crash.title(), crash.trace());
                }
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "An earlier exit is not readable", e);
            }
        }
        if (last != seen) {
            prefs.edit().putLong(PREF_EXITS_SEEN, last).apply();
        }
        save();
    }

    private static void addFreeze(List<String> frames) {
        String at = frames.isEmpty() ? "" : frames.get(0);
        for (int i = frames.size() - 1; i >= 0; i--) {
            at = frames.get(i).startsWith("at " + APP) ? frames.get(i) : at;
        }
        final int end = at.indexOf('(');
        final int dot = end < 0 ? -1 : at.lastIndexOf('.', end);
        final String owner = dot < 0 ? "" : at.substring(3, dot);
        add("anr", areaOfClass(owner), "Not responding" + (dot < 0 ? "" : " in " + shortName(owner, at.substring(dot + 1, end))),
                "ANR\n\t" + String.join("\n\t", frames));
    }

    /** The main thread's frames in a freeze's trace; the rest is not looked at. */
    static List<String> mainThread(InputStream in) throws IOException {
        final List<String> out = new ArrayList<>();
        final BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        boolean inside = false;
        String line;
        for (int n = 0; n < 20_000 && (line = reader.readLine()) != null; n++) {
            if (!inside) {
                inside = line.startsWith("\"main\"");
            } else if (line.trim().isEmpty() || out.size() == MAX_FRAMES) {
                break;
            } else if (line.trim().startsWith("at ")) {
                out.add(line.trim());
            }
        }
        return out;
    }

    private static byte[] readUpTo(InputStream in, int max) throws IOException {
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        final byte[] buf = new byte[64 * 1024];
        for (int n; out.size() < max && (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /**
     * What Android's record of a native crash (tombstone.proto) says about
     * the thread that crashed: the signal and the libraries it was in. Its
     * memory, registers, log and abort message, which can hold spoken text,
     * are skipped unread.
     */
    static final class NativeCrash {
        String signal = "";
        final List<String[]> frames = new ArrayList<>(); // {library, function or address}

        /** A line of jni/crashNote.c: "SIGSEGV 1a2b 0 3c4d", where 0 is outside our library. */
        static NativeCrash ofNote(String note) {
            final NativeCrash out = new NativeCrash();
            final String[] parts = note.trim().split(" ");
            if (!parts[0].matches("SIG[A-Z]+")) {
                return out;
            }
            out.signal = parts[0];
            for (int i = 1; i < parts.length; i++) {
                if (parts[i].matches("[0-9a-f]{1,16}") && (i == 1 || !parts[i].equals("0"))) {
                    out.frames.add(new String[] {parts[i].equals("0") ? "system" : "libttsespeak.so", "0x" + parts[i]});
                }
            }
            return out;
        }

        static NativeCrash read(byte[] data) {
            final NativeCrash out = new NativeCrash();
            final Proto p = new Proto(data, 0, data.length);
            long crashed = -1;
            final List<Proto> threads = new ArrayList<>();
            while (p.next()) {
                if (p.field == 6) {
                    crashed = p.value;
                } else if (p.field == 10 && p.bytes != null) {
                    final Proto signal = p.bytes;
                    while (signal.next()) {
                        if (signal.field == 2 && signal.bytes != null) {
                            out.signal = signal.bytes.text();
                        }
                    }
                } else if (p.field == 16 && p.bytes != null) {
                    threads.add(p.bytes);
                }
            }
            for (Proto entry : threads) {
                long id = -1;
                Proto thread = null;
                while (entry.next()) {
                    if (entry.field == 1) {
                        id = entry.value;
                    } else if (entry.field == 2) {
                        thread = entry.bytes;
                    }
                }
                while (id == crashed && thread != null && thread.next()) {
                    if (thread.field == 4 && thread.bytes != null && out.frames.size() < MAX_FRAMES) {
                        out.frames.add(frame(thread.bytes));
                    }
                }
            }
            return out;
        }

        private static String[] frame(Proto p) {
            String function = "";
            String file = "";
            long address = 0;
            while (p.next()) {
                if (p.field == 1) {
                    address = p.value;
                } else if (p.field == 4 && p.bytes != null) {
                    function = p.bytes.text();
                } else if (p.field == 6 && p.bytes != null) {
                    file = p.bytes.text();
                }
            }
            final String library = file.substring(Math.max(file.lastIndexOf('/'), file.lastIndexOf('!')) + 1);
            return new String[] {library.replaceAll("[^\\w.]", "_"), function.matches("[\\w$]+") ? function
                    : "0x" + Long.toHexString(address)};
        }

        /** The first of our own libraries in the stack: the crash itself is often in the system's memory code. */
        private String[] own() {
            for (String[] f : frames) {
                if (f[0].equals("libttsespeak.so") || f[0].startsWith("libonnxruntime")) {
                    return f;
                }
            }
            return frames.isEmpty() ? null : frames.get(0);
        }

        String title() {
            final String[] own = own();
            return "Native crash " + signal + (own == null ? "" : " in " + own[0]
                    + (own[1].startsWith("0x") ? "" : " " + own[1]));
        }

        String area() {
            final String[] own = own();
            return own == null ? "app" : own[0].startsWith("libonnxruntime") ? "natural"
                    : own[0].equals("libttsespeak.so") ? "speech" : "app";
        }

        String trace() {
            final StringBuilder out = new StringBuilder("Native crash");
            for (String[] f : frames) {
                out.append("\n\tat ").append(f[0]).append('.').append(f[1]).append("(Native Method)");
            }
            return out.toString();
        }
    }

    /** One protobuf message, read field by field. */
    private static final class Proto {
        private final byte[] data;
        private final int start;
        private final int end;
        private int at;
        int field;
        long value;
        Proto bytes;

        Proto(byte[] data, int start, int end) {
            this.data = data;
            this.start = start;
            this.end = end;
            at = start;
        }

        /** The next field; false at the end, or where the data makes no sense. */
        boolean next() {
            if (at >= end) {
                return false;
            }
            final long tag = varint();
            field = (int) (tag >>> 3);
            value = 0;
            bytes = null;
            final int kind = (int) (tag & 7);
            long size = 0;
            if (kind == 0) {
                value = varint();
            } else {
                size = kind == 1 ? 8 : kind == 5 ? 4 : kind == 2 ? varint() : -1;
            }
            if (size < 0 || size > end - at) {
                at = end;
                return false;
            }
            if (kind == 2) {
                bytes = new Proto(data, at, at + (int) size);
            }
            at += (int) size;
            return true;
        }

        private long varint() {
            long out = 0;
            for (int shift = 0; at < end && shift < 64; shift += 7) {
                final byte b = data[at++];
                out |= (long) (b & 0x7f) << shift;
                if (b >= 0) {
                    break;
                }
            }
            return out;
        }

        String text() {
            return new String(data, start, end - start, StandardCharsets.UTF_8);
        }
    }

    // The queue and sending it

    private static File file() {
        return new File(EspeakApp.getStorageContext().getFilesDir(), QUEUE_FILE);
    }

    /** Call with {@link #LOCK}. */
    private static Map<String, JSONObject> queue() {
        if (sQueue == null) {
            sQueue = new LinkedHashMap<>();
            try {
                if (file().isFile()) {
                    final JSONArray saved = new JSONArray(FileUtils.readText(file()));
                    for (int i = 0; i < saved.length(); i++) {
                        sQueue.put(keyOf(saved.getJSONObject(i)), saved.getJSONObject(i));
                    }
                }
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Damaged queue started over", e);
            }
        }
        return sQueue;
    }

    private static String keyOf(JSONObject p) {
        return p.optString("kind") + '|' + p.optString("area") + '|' + p.optString("title");
    }

    private static void add(String kind, String area, String title, String trace) {
        synchronized (LOCK) {
            put(queue(), kind, area, title, trace);
        }
    }

    /** Counts a problem already waiting; a crash takes another problem's place when the queue is full. */
    static void put(Map<String, JSONObject> queue, String kind, String area, String title, String trace) {
        try {
            final JSONObject p = new JSONObject().put("kind", kind).put("area", area).put("title", title);
            final JSONObject same = queue.get(keyOf(p));
            if (same != null) {
                same.put("count", Math.min(1000, same.optInt("count", 1) + 1));
                return;
            }
            if (queue.size() >= MAX_QUEUE && "crash".equals(kind)) {
                for (Map.Entry<String, JSONObject> e : queue.entrySet()) {
                    if (!"crash".equals(e.getValue().optString("kind"))) {
                        queue.remove(e.getKey());
                        break;
                    }
                }
            }
            if (queue.size() < MAX_QUEUE) {
                queue.put(keyOf(p), p.put("trace", trace.substring(0, Math.min(trace.length(), 6000))).put("count", 1));
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e); // only for numbers JSON cannot write
        }
    }

    private static void save() {
        synchronized (LOCK) {
            try {
                if (queue().isEmpty()) {
                    //noinspection ResultOfMethodCallIgnored
                    file().delete();
                } else {
                    FileUtils.write(file(), new JSONArray(queue().values()).toString());
                }
            } catch (IOException e) {
                Log.w(TAG, "Queue not stored", e);
            }
        }
    }

    /** As much of the queue as fits one request. */
    static JSONObject batch(JSONObject app, List<JSONObject> queued) throws JSONException {
        for (int n = queued.size(); ; n--) {
            final JSONObject out = new JSONObject().put("app", app).put("problems", new JSONArray(queued.subList(0, n)));
            if (n <= 1 || out.toString().getBytes(StandardCharsets.UTF_8).length <= MAX_SEND_BYTES) {
                return out;
            }
        }
    }

    private static final Object SENDING = new Object();

    private static void send(Context context) {
        if (!isOn() || !context.getSystemService(UserManager.class).isUserUnlocked()) {
            return; // before the first unlock: at the next start or problem
        }
        synchronized (SENDING) {
            try {
                final JSONObject body;
                synchronized (LOCK) {
                    if (queue().isEmpty()) {
                        return;
                    }
                    body = batch(app(), new ArrayList<>(queue().values()));
                }
                final int code = post(BuildConfig.PROBLEMS_URL, body.toString().getBytes(StandardCharsets.UTF_8));
                if (code != 200 && code != 400 && code != 413) { // those two it could never use
                    Log.i(TAG, "Problem reports kept for later: HTTP " + code);
                    return;
                }
                final JSONArray sent = new JSONObject(body.toString()).getJSONArray("problems");
                synchronized (LOCK) {
                    for (int i = 0; i < sent.length(); i++) {
                        final String key = keyOf(sent.getJSONObject(i));
                        final JSONObject now = queue().get(key);
                        final int more = now == null ? 0 : now.optInt("count") - sent.getJSONObject(i).optInt("count");
                        if (more > 0) {
                            now.put("count", more); // it happened again meanwhile
                        } else {
                            queue().remove(key);
                        }
                    }
                }
                save();
            } catch (IOException e) {
                Log.i(TAG, "Problem reports kept for later: " + e.getClass().getSimpleName());
            } catch (JSONException | RuntimeException e) {
                Log.w(TAG, "Problem reports not sent", e);
            }
        }
    }

    private static JSONObject app() throws JSONException {
        final String maker = Build.MANUFACTURER;
        final String phone = Build.MODEL.toLowerCase(java.util.Locale.ROOT).startsWith(maker.toLowerCase(java.util.Locale.ROOT))
                ? Build.MODEL : maker + " " + Build.MODEL;
        return new JSONObject().put("v", BuildConfig.VERSION_NAME).put("vc", BuildConfig.VERSION_CODE)
                .put("sdk", Build.VERSION.SDK_INT).put("phone", phone);
    }

    static int post(String url, byte[] body) throws IOException {
        final HttpURLConnection conn = (HttpURLConnection) java.net.URI.create(url).toURL().openConnection();
        try {
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(15_000);
            conn.setInstanceFollowRedirects(false);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("User-Agent", "eSpeakNG-Android/" + BuildConfig.VERSION_NAME);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            return conn.getResponseCode();
        } finally {
            conn.disconnect();
        }
    }
}
