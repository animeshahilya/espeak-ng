package com.animeshahilya.espeakng.piper;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

/**
 * Compares voice models as the app runs them: optimized once, then memory-mapped. Inputs other than
 * the tokens get 0 or 1, or NAME.f32 from the same folder. Not pass/fail: read "ModelSpeed" from logcat.
 * adb push *.onnx /data/local/tmp/models/ (skipped without them); -e threads 4 -e rounds 6
 * -e only NAME, -e unpack 1 to also try int8 weights unpacked at load, -e config KEY=VALUE to also
 * try a session setting (mlas.enable_gemm_fastmath_arm64_bfloat16=1), -e profile 1 for the ten
 * costliest operators, -e lengths 8,45 for other input lengths. Models take turns and swap places, so heat and clock changes hit them alike.
 */
@RunWith(AndroidJUnit4.class)
public class ModelSpeedDeviceTest {
    private static final String TAG = "ModelSpeed";
    /** Tokens of a word, a short sentence and a full chunk. */
    private static int[] sLengths = {8, 45, 180};
    private static final java.util.Set<String> TOKENS =
            new java.util.HashSet<>(Arrays.asList("tokens", "input", "input_ids"));

    @Test
    public void compare() throws Exception {
        final Bundle args = InstrumentationRegistry.getArguments();
        final int threads = Integer.parseInt(args.getString("threads", "4"));
        final int rounds = Integer.parseInt(args.getString("rounds", "6"));
        final String only = args.getString("only", "");
        if (args.containsKey("lengths")) { // -e lengths 80,160: also a decoder's frames
            sLengths = Arrays.stream(args.getString("lengths").split(",")).mapToInt(Integer::parseInt).toArray();
        }
        final File[] models = new File("/data/local/tmp/models").listFiles((d, n) -> n.endsWith(".onnx") && n.contains(only));
        Assume.assumeTrue("no models pushed", models != null && models.length > 0);
        Arrays.sort(models);
        final Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final File dir = new File(ctx.getCacheDir(), "model-speed");
        dir.mkdirs();
        final Map<String, OrtSession> sessions = new java.util.LinkedHashMap<>();
        final List<java.nio.ByteBuffer> maps = new ArrayList<>(); // sessions read these; collected = unmapped
        final Map<String, List<Float>> times = new HashMap<>();
        final Map<String, Long> samples = new HashMap<>();
        try {
            for (File model : models) {
                for (boolean fold : args.containsKey("unpack") ? new boolean[] {false, true} : new boolean[] {false}) {
                    final File ort = new File(dir, model.getName() + fold + ".ort");
                    if (!ModelFiles.saveOptimized(model, ort, threads)) {
                        Log.i(TAG, model.getName() + " does not load");
                        continue;
                    }
                    final long t = System.nanoTime();
                    if (!fold) {
                        maps.add(ModelFiles.map(ort));
                    }
                    sessions.put(model.getName() + (fold ? " unpacked" : ""), fold
                            ? PiperModel.open(model, null, threads, true)
                            : PiperModel.open(null, maps.get(maps.size() - 1), threads));
                    if (args.containsKey("config")) {
                        final String[] kv = args.getString("config").split("=", 2);
                        try (OrtSession.SessionOptions o = PiperModel.options(threads)) {
                            o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT);
                            o.addConfigEntry(kv[0], kv[1]);
                            sessions.put(model.getName() + (fold ? " unpacked" : "") + " " + kv[0],
                                    PiperModel.env().createSession(ort.getAbsolutePath(), o));
                        }
                    }
                    Log.i(TAG, String.format(Locale.US, "%s fold=%b load %.0f ms, %.1f MB", model.getName(), fold,
                            (System.nanoTime() - t) / 1e6, ort.length() / 1e6));
                }
            }
            final List<Map.Entry<String, OrtSession>> order = new ArrayList<>(sessions.entrySet());
            for (int round = 0; round <= rounds; round++) {
                for (int length : sLengths) {
                    java.util.Collections.rotate(order, 1);
                    for (Map.Entry<String, OrtSession> e : order) {
                        for (int i = 0; i < 3; i++) {
                            final float ms = run(e.getValue(), length);
                            samples.put(e.getKey() + "|" + length, sSamples);
                            if (round > 0 && i > 0) { // the first of three finds cold caches
                                times.computeIfAbsent(e.getKey() + "|" + length, k -> new ArrayList<>()).add(ms);
                            }
                        }
                    }
                }
                Thread.sleep(300);
            }
            for (String name : sessions.keySet()) {
                final StringBuilder line = new StringBuilder("RESULT threads=" + threads + " " + name);
                for (int length : sLengths) {
                    final Float[] v = times.get(name + "|" + length).toArray(new Float[0]);
                    Arrays.sort(v);
                    line.append(String.format(Locale.US, " | %d: %.1f (%.1f) for %d samples", length, v[v.length / 2], v[0],
                            samples.get(name + "|" + length)));
                }
                Log.i(TAG, line.toString());
            }
            if (args.containsKey("profile")) {
                for (File model : models) {
                    profile(new File(dir, model.getName() + false + ".ort"), threads, new File(dir, "profile"));
                }
            }
            Log.i(TAG, "done, " + maps.size() + " mappings held");
        } finally {
            for (OrtSession s : sessions.values()) {
                PiperModel.closeQuietly(s);
            }
            final File[] made = dir.listFiles();
            if (made != null) {
                for (File f : made) {
                    f.delete();
                }
            }
            dir.delete();
        }
    }

    /** Mean milliseconds per run by operator, for the longest input. */
    private static void profile(File ort, int threads, File out) throws Exception {
        final int runs = 8;
        final String path;
        try (OrtSession.SessionOptions o = PiperModel.options(threads)) {
            o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT);
            o.enableProfiling(out.getAbsolutePath());
            try (OrtSession s = PiperModel.env().createSession(ort.getAbsolutePath(), o)) {
                for (int i = 0; i < runs; i++) {
                    run(s, sLengths[sLengths.length - 1]);
                }
                path = s.endProfiling();
            }
        }
        final Map<String, Double> cost = new HashMap<>();
        final org.json.JSONArray events = new org.json.JSONArray(new String(
                java.nio.file.Files.readAllBytes(new File(path).toPath()), java.nio.charset.StandardCharsets.UTF_8));
        for (int i = 0; i < events.length(); i++) {
            final org.json.JSONObject e = events.getJSONObject(i);
            if (e.optString("name").endsWith("_kernel_time")) {
                cost.merge(e.getJSONObject("args").getString("op_name"), e.getDouble("dur") / 1000 / runs, Double::sum);
            }
        }
        final StringBuilder line = new StringBuilder("PROFILE " + ort.getName());
        cost.entrySet().stream().sorted((a, b) -> Double.compare(b.getValue(), a.getValue())).limit(14)
                .forEach(e -> line.append(String.format(Locale.US, " %s %.1f", e.getKey(), e.getValue())));
        Log.i(TAG, line.toString());
    }

    /** Samples in the last run's audio: what a time is worth. */
    private static long sSamples;

    private static float run(OrtSession session, int length) throws Exception {
        final Random random = new Random(length);
        final long[] tokens = new long[length + 3];
        tokens[0] = 1;
        for (int i = 1; i <= length; i++) {
            tokens[i] = 20 + random.nextInt(25);
        }
        tokens[length + 1] = 6;
        tokens[length + 2] = 2;
        final Map<String, OnnxTensor> in = new HashMap<>();
        try {
            for (Map.Entry<String, NodeInfo> e : session.getInputInfo().entrySet()) {
                final TensorInfo info = (TensorInfo) e.getValue().getInfo();
                final long[] shape = info.getShape();
                int size = 1;
                for (int i = 0; i < shape.length; i++) {
                    shape[i] = shape[i] > 0 ? shape[i] : i == 0 ? 1 : tokens.length;
                    size *= (int) shape[i];
                }
                if (info.type == OnnxJavaType.INT64) {
                    in.put(e.getKey(), OnnxTensor.createTensor(PiperModel.env(),
                            LongBuffer.wrap(TOKENS.contains(e.getKey()) ? tokens
                                    : e.getKey().equals("input_lengths") ? new long[] {tokens.length} : new long[size]), shape));
                } else {
                    final float[] v = new float[size];
                    Arrays.fill(v, e.getKey().equals("speed") || e.getKey().equals("pitch_range") ? 1f : 0f);
                    if (e.getKey().equals("scales")) { // no duration noise: every run speaks the same length
                        v[0] = 0.667f;
                        v[1] = 1f;
                    }
                    final File given = new File("/data/local/tmp/models", e.getKey() + ".f32"); // Kitten's style
                    if (given.isFile()) {
                        java.nio.ByteBuffer.wrap(java.nio.file.Files.readAllBytes(given.toPath()))
                                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(v);
                    }
                    in.put(e.getKey(), OnnxTensor.createTensor(PiperModel.env(), FloatBuffer.wrap(v), shape));
                }
            }
            final long t = System.nanoTime();
            try (OrtSession.Result r = session.run(in)) {
                final float ms = (System.nanoTime() - t) / 1e6f;
                sSamples = ((TensorInfo) r.get(0).getInfo()).getNumElements();
                return ms;
            }
        } finally {
            for (OnnxTensor t : in.values()) {
                t.close();
            }
        }
    }
}
