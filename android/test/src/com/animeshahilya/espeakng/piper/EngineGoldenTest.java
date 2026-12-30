/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Every kind of natural voice through the whole of {@link PiperEngine}, over
 * a runtime in Java ({@link OrtSession}): what each model is fed, the audio
 * delivered and where its words start, against test/resources/engine_golden.txt.
 * A change that is not meant to alter speech leaves that file alone; one that
 * is copies build/engine_golden.txt over it, and the diff names the kinds it
 * touched. build/engine_golden.log has every tensor in full.
 */
public class EngineGoldenTest {
    private static final String LONG = "Hello there, my friend and good neighbour. "
            + "Today we read a longer passage, with several clauses, so that chunks follow each other. Is it fine? Yes.";
    private static final int HOP_FRAMES = 3;

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private static final StringBuffer LOG = new StringBuffer();

    @BeforeClass
    public static void clear() {
        LOG.setLength(0);
    }

    // ---- the models ------------------------------------------------------------------

    /** What the models were fed since the last look: a sum, as Pocket makes two chunks at a time. */
    private final java.util.concurrent.atomic.AtomicLong fed = new java.util.concurrent.atomic.AtomicLong();

    private volatile Runnable duringRun = () -> { };

    private void feed(Map<String, OnnxTensor> inputs) {
        long hash = 7;
        final StringBuilder log = new StringBuilder();
        for (Map.Entry<String, OnnxTensor> e : new TreeMap<>(inputs).entrySet()) {
            final OnnxTensor t = e.getValue();
            final FloatBuffer f = t.getFloatBuffer();
            final int values = f != null ? Arrays.hashCode(f.array()) : Arrays.hashCode(t.getLongBuffer().array());
            final long[] shape = t.getInfo().getShape();
            hash = 31 * (31 * (31 * hash + e.getKey().hashCode()) + Arrays.hashCode(shape)) + values;
            log.append("  ").append(e.getKey()).append(Arrays.toString(shape)).append(' ')
                    .append(f == null ? Arrays.toString(t.getLongBuffer().array())
                            : f.remaining() <= 300 ? Arrays.toString(f.array()) : "#" + values).append('\n');
        }
        fed.addAndGet(hash);
        LOG.append(log);
    }

    private static long id(OnnxTensor ids, int i) {
        return ids.getLongBuffer().get(i);
    }

    private static int framesOf(long id) {
        return HOP_FRAMES + (int) (id * 7 % 5);
    }

    /** One frame of audio that tells its symbol; the first ids of any vocabulary are blanks and marks. */
    private static void frame(float[] out, int at, int hop, double symbol) {
        final double amplitude = symbol < 3 ? 0.0004 : 0.05 + 0.01 * (symbol % 17);
        for (int i = 0; i < hop; i++) {
            out[at + i] = (float) (amplitude * Math.sin(2 * Math.PI * i * (2 + symbol % 5) / hop));
        }
    }

    private static OnnxTensor floats(float[] values, long... shape) throws OrtException {
        return OnnxTensor.createTensor(null, FloatBuffer.wrap(values), shape);
    }

    /** A graph whose inputs and outputs are given, over {@code body}. */
    private OrtSession.Graph graph(List<String> inputs, List<String> outputs, Body body) {
        final Set<String> in = new LinkedHashSet<>(inputs);
        return new OrtSession.Graph() {
            @Override
            public Set<String> inputs() {
                return in;
            }

            @Override
            public List<String> outputs() {
                return outputs;
            }

            @Override
            public List<OnnxTensor> run(Map<String, OnnxTensor> given) throws OrtException {
                feed(given);
                duringRun.run();
                return body.run(given);
            }
        };
    }

    private interface Body {
        List<OnnxTensor> run(Map<String, OnnxTensor> inputs) throws OrtException;
    }

    /** Ids to audio in one go. @param longDurations int64 frames, as tiny-voca's */
    private OrtSession.Graph whole(String ids, int hop, boolean longDurations, String... others) {
        final List<String> inputs = new ArrayList<>(Arrays.asList(others));
        inputs.add(ids);
        return graph(inputs, Arrays.asList("audio", "durations"), in -> {
            final int n = (int) in.get(ids).getInfo().getShape()[1];
            final long[] frames = new long[n];
            int total = 0;
            for (int i = 0; i < n; i++) {
                total += frames[i] = framesOf(id(in.get(ids), i));
            }
            final float[] audio = new float[total * hop];
            final float[] asFloats = new float[n];
            int at = 0;
            for (int i = 0; i < n; i++) {
                asFloats[i] = frames[i];
                for (int k = 0; k < frames[i]; k++, at += hop) {
                    frame(audio, at, hop, id(in.get(ids), i));
                }
            }
            return Arrays.asList(floats(audio, 1, audio.length), longDurations
                    ? OnnxTensor.createTensor(null, LongBuffer.wrap(frames), new long[] {1, n})
                    : floats(asFloats, 1, n));
        });
    }

    /** The first half of a voice split in two: a latent of two channels, and a speaker vector. */
    private OrtSession.Graph encoder(String... inputs) {
        return graph(Arrays.asList(inputs), Arrays.asList("z", "g", "durations"), in -> {
            final OnnxTensor ids = in.get(inputs[0]);
            final int n = (int) ids.getInfo().getShape()[1];
            int total = 0;
            for (int i = 0; i < n; i++) {
                total += framesOf(id(ids, i));
            }
            final float[] z = new float[2 * total];
            final float[] durations = new float[n];
            int at = 0;
            for (int i = 0; i < n; i++) {
                durations[i] = framesOf(id(ids, i));
                for (int k = 0; k < durations[i]; k++, at++) {
                    z[at] = id(ids, i);
                    z[total + at] = k;
                }
            }
            return Arrays.asList(floats(z, 1, 2, total), floats(new float[] {1, 2, 3}, 1, 3, 1),
                    floats(durations, 1, n));
        });
    }

    private OrtSession.Graph decoder(int hop) {
        return graph(Arrays.asList("z", "g"), Collections.singletonList("audio"), in -> {
            final int span = (int) in.get("z").getInfo().getShape()[2];
            final FloatBuffer z = in.get("z").getFloatBuffer();
            final float[] audio = new float[span * hop];
            for (int f = 0; f < span; f++) {
                frame(audio, f * hop, hop, z.get(f));
            }
            return Collections.singletonList(floats(audio, 1, 1, audio.length));
        });
    }

    // ---- one request -----------------------------------------------------------------

    /** eSpeak's part: a record a sentence, its text for IPA with a stress mark on every "a" and "o". */
    private static final PiperEngine.Phonemizer PHONEMIZER = (voice, text, ties) -> {
        LOG.append("  phonemize ").append(voice).append(ties ? " tied " : " ").append(text).append('\n');
        final StringBuilder out = new StringBuilder();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (".?!".indexOf(text.charAt(i)) >= 0 || i == text.length() - 1) {
                out.append("S\u001f").append(start).append('\u001f').append(i + 1).append('\u001f')
                        .append(text.substring(start, i + 1).trim().toLowerCase(java.util.Locale.ROOT)
                                .replace("a", "\u02c8a").replace("o", "\u02cco")).append('\u001e');
                start = i + 1;
            }
        }
        return out.toString();
    };

    /** Speed by dropping or repeating samples, across the pieces of a chunk. */
    private static final PiperEngine.TimeStretcher STRETCHER = (rate, speed, pitch) -> {
        LOG.append("  stretch ").append(rate).append(' ').append(speed).append(' ').append(pitch).append('\n');
        return new PiperEngine.TimeStretcher.Stream() {
            private double at;
            private boolean closed;

            @Override
            public short[] write(short[] samples, boolean last) {
                assertTrue("written after close", !closed);
                final short[] out = new short[(int) (samples.length / speed) + 2];
                int n = 0;
                for (; at < samples.length; at += speed) {
                    out[n++] = samples[(int) at];
                }
                at -= samples.length;
                closed = last;
                return Arrays.copyOf(out, n);
            }

            @Override
            public void close() {
                closed = true;
            }
        };
    };

    private PiperEngine engine = PiperEngine.get();
    private final Map<String, String> results = new LinkedHashMap<>();

    private void say(String kind, String what, PiperModel model, String text, PiperEngine.Params params)
            throws Exception {
        LOG.append(kind).append(' ').append(what).append('\n');
        fed.set(0);
        final long[] hash = {7, 7};
        final int[] count = {0, 0};
        final int frames = engine.synthesize(model, text, PHONEMIZER, STRETCHER, params,
                new PiperEngine.Output() {
                    @Override
                    public void word(int position, int length, int frame) {
                        hash[0] = 31 * (31 * (31 * hash[0] + position) + length) + frame;
                        count[0]++;
                    }

                    @Override
                    public boolean audio(byte[] pcm) {
                        hash[1] = 31 * hash[1] + Arrays.hashCode(pcm);
                        count[1] += pcm.length;
                        return true;
                    }
                });
        if (model.streamsFrames()) {
            // Two chunks are made at a time, and the voice's average takes them as they end: the next
            // text starts from the same one, whichever was first.
            engine.mStreamer.submit(() -> { }).get();
            engine.mVoiceLevel.put(model.config.key, 0.02);
        }
        assertEquals(kind + " " + what, 2 * frames, count[1]);
        results.put(kind + " " + what, frames + " samples " + Long.toHexString(hash[1]) + ", " + count[0]
                + " words " + Long.toHexString(hash[0]) + ", fed " + Long.toHexString(fed.get()));
    }

    private void everyWay(String kind, PiperModel model) throws Exception {
        say(kind, "label", model, "Battery on", new PiperEngine.Params());
        say(kind, "label again", model, "Battery on", new PiperEngine.Params()); // the phrase cache
        say(kind, "marks only", model, "...", new PiperEngine.Params());
        say(kind, "passage", model, LONG, new PiperEngine.Params());
        final PiperEngine.Params p = new PiperEngine.Params();
        p.speed = 1.5f;
        p.speakerId = 1;
        p.noiseScale = 0.5f;
        p.noiseW = 0.25f;
        say(kind, "quicker, second speaker, calm", model, LONG, p);
        p.speed = 3f;
        p.pitch = 1.2f;
        p.volume = 0.5f;
        p.pauseScale = 50;
        say(kind, "fastest, higher, softer", model, LONG, p);
        p.speed = 0.6f;
        p.trimSilence = false;
        say(kind, "slow, untrimmed", model, LONG, p);
        model.close();
    }

    private static PiperVoiceConfig fixture(String key, String file) throws Exception {
        return PiperVoiceConfig.parse(key, new String(Files.readAllBytes(Paths.get("test", "resources", file)),
                StandardCharsets.UTF_8));
    }

    private static PiperVoiceConfig letters(String key, String type, int rate, int speakers) throws Exception {
        final org.json.JSONObject ids = new org.json.JSONObject();
        final String symbols = "_^$ ,.?!'abcdefghijklmnopqrstuvwxyz\u02c8\u02cc";
        for (int i = 0; i < symbols.length(); i++) {
            ids.put(symbols.substring(i, i + 1), new org.json.JSONArray().put(i));
        }
        return PiperVoiceConfig.parse(key, new org.json.JSONObject().put("phoneme_type", type)
                .put("audio", new org.json.JSONObject().put("sample_rate", rate))
                .put("espeak", new org.json.JSONObject().put("voice", "en-us"))
                .put("num_speakers", speakers).put("phoneme_id_map", ids).toString());
    }

    private PiperModel model(PiperVoiceConfig config, OrtSession.Graph graph, OrtSession.Graph decoder)
            throws Exception {
        assertTrue(config.key, config.isSupported());
        return new PiperModel(config, new File(folder.newFolder(), "model.onnx"), new PiperModel.SessionGroup(
                new OrtSession(graph), null, decoder == null ? null : new OrtSession(decoder), null));
    }

    @Test
    public void everyKindSpeaksAsBefore() throws Exception {
        everyWay("piper", model(letters("en_US-whole-medium", "espeak", 22050, 1),
                whole("input", 256, false, "input_lengths", "scales"), null));
        final PiperModel split = model(letters("en_US-split-medium", "espeak", 22050, 3),
                encoder("input", "input_lengths", "scales", "sid"), decoder(256));
        // A second voice over the same sessions knows how fast they decode, but not its own level yet
        final PiperModel shared = split.withConfig(letters("en_US-shared-medium", "espeak", 22050, 3), split.file);
        say("piper split", "to time the decoder", split, "Battery on", new PiperEngine.Params());
        say("piper shared", "first words", shared, LONG, new PiperEngine.Params());
        everyWay("piper shared", shared);
        everyWay("piper split", split);
        everyWay("hissy", model(letters("en_US-ljspeech-high", "espeak", 22050, 1),
                encoder("input", "input_lengths", "scales"), decoder(256)));
        everyWay("letters with a lead-in", model(letters("en_IN-letters-medium", "text", 22050, 1),
                encoder("input", "input_lengths", "scales"), decoder(256)));
        everyWay("letters in short chunks", model(letters("en_IN-rahul-medium", "text", 24000, 1),
                encoder("input", "input_lengths", "scales"), decoder(256)));
        everyWay("mms", model(letters("en_US-mms-medium", "text", 16000, 1),
                whole("x", 256, false, "x_length", "noise_scale", "length_scale", "noise_scale_w"), null));

        final String[] tinyVoca = {"stress", "voice", "speed", "pitch_shift", "pitch_range"};
        everyWay("tiny-voca", model(fixture("en_US-tiny_voca_m2-medium", "tiny_voca_m2.onnx.json"),
                whole("tokens", 256, true, tinyVoca), null));
        everyWay("tiny-voca tones", model(fixture("vi_VN-tiny_voca_f-medium", "tiny_voca_vi_f.onnx.json"),
                whole("tokens", 256, true, tinyVoca), null));
        everyWay("tiny-voca pitched", model(fixture("ru_RU-tiny_vanya_f-medium", "tiny_vanya_f.onnx.json"),
                whole("tokens", 256, true, "stress", "voice", "speed", "pitch_shift", "pitch_range",
                        "pitch_offset"), null));
        everyWay("tiny-voca indic", model(fixture("hi_IN-tiny_voca_indic-medium", "tiny_voca_indic_hi.onnx.json"),
                whole("tokens", 256, true, "nasal", "voice", "speed", "pitch_shift", "pitch_range", "langs",
                        "style"), null));

        for (String kitten : new String[] {"hi_IN-kitten_arjun-medium", "de_DE-kitten_lukas-medium"}) {
            final PiperModel m = model(fixture(kitten, kitten.substring(6, kitten.lastIndexOf('-')) + ".onnx.json"),
                    whole("input_ids", 600, true, "style", "speed"), null);
            final java.nio.ByteBuffer style = java.nio.ByteBuffer.allocate(4 * 40 * Kitten.DIM)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 40 * Kitten.DIM; i++) {
                style.putFloat(i);
            }
            Files.write(new File(m.file.getParentFile(), Kitten.STYLE).toPath(), style.array());
            everyWay(kitten.substring(0, 5) + " kitten", m);
        }
        final PiperVoiceConfig paradee = letters("pt_BR-paradee_alex-medium", "paradee", 24000, 2);
        everyWay("paradee", model(paradee, whole("input_ids", 600, false, "speed"), null));
        everyWay("paradee voices", model(letters("pt_BR-paradee_all-medium", "paradee", 24000, 2),
                whole("input_ids", 600, false, "speed", "voice"), null));
        // A passage's second chunk renders while its first is still streamed: it sounds the same
        // whether that stream is done at once or slow, as on a phone.
        engine = new PiperEngine();
        everyWay("pocket", pocket());
        final Map<String, String> atOnce = new LinkedHashMap<>(results);
        duringRun = () -> {
            if ("piper-stream".equals(Thread.currentThread().getName())) {
                java.util.concurrent.locks.LockSupport.parkNanos(8_000_000L);
            }
        };
        engine = new PiperEngine();
        everyWay("pocket", pocket());
        assertEquals(atOnce, results);

        final StringBuilder now = new StringBuilder();
        for (Map.Entry<String, String> e : results.entrySet()) {
            now.append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        }
        final File build = new File("build");
        Files.write(new File(build, "engine_golden.txt").toPath(), now.toString().getBytes(StandardCharsets.UTF_8));
        Files.write(new File(build, "engine_golden.log").toPath(), LOG.toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(new String(Files.readAllBytes(Paths.get("test", "resources", "engine_golden.txt")),
                StandardCharsets.UTF_8).replace("\r", ""), now.toString());
    }

    /** Every model run is under the crash guard, a Pocket chunk played while it is made too. */
    @Test
    public void everyRunIsGuarded() throws Exception {
        final PiperEngine engine = new PiperEngine();
        final java.util.concurrent.atomic.AtomicInteger open = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        engine.setNativeGuard(new PiperEngine.NativeGuard() {
            @Override
            public void enter(String key) {
                open.incrementAndGet();
                runs.incrementAndGet();
            }

            @Override
            public void exit(String key) {
                open.decrementAndGet();
            }
        });
        final PiperModel model = pocket();
        final PiperEngine.Output out = new PiperEngine.Output() {
            @Override
            public void word(int position, int length, int frame) {
            }

            @Override
            public boolean audio(byte[] pcm) {
                return true;
            }
        };
        // The first chunk renders whole and teaches the voice's level; the second streams.
        for (int i = 1; i <= 2; i++) {
            assertTrue(engine.synthesize(model, "Sentence number " + i + ".", PHONEMIZER, null,
                    new PiperEngine.Params(), out) > 0);
            assertEquals(i, runs.get());
            assertEquals(0, open.get());
        }
    }

    /** "Fuller voice sound" changes the sound and nothing else: length, trims and word times stay, faster speech too. */
    @Test
    public void fullerSoundKeepsTheTimes() throws Exception {
        final PiperModel model = model(letters("en_US-fuller-medium", "espeak", 22050, 1),
                encoder("input", "input_lengths", "scales"), decoder(256));
        for (float speed : new float[] {1f, 3f}) {
            final PiperEngine.Params params = new PiperEngine.Params();
            params.speed = speed;
            say("fuller", "rendered", model, LONG, params);
            say("fuller", "remembered", model, LONG, params);
            params.tone = new float[] {4f, 1.5f, -2f, 3f, -4f, -1f};
            say("fuller", "on", model, LONG, params.copy());
            final String[] off = results.remove("fuller remembered").split(" ");
            final String[] on = results.remove("fuller on").split(" ");
            assertEquals(off[0], on[0]); // samples
            assertNotEquals(off[2], on[2]); // the sound
            assertEquals(off[3] + off[5], on[3] + on[5]); // words and their times
        }
        model.close();
    }

    /** A voice's level outlives the service, so its first chunk after a restart can play in short pieces. */
    @Test
    public void aVoicesLevelIsRemembered() throws Exception {
        final File onnx = new File(folder.newFolder(), "remembered.onnx");
        Files.write(onnx.toPath(), new byte[16]);
        final PiperVoiceConfig config = letters("en_US-remembered-medium", "espeak", 22050, 1);
        final PiperModel model = model(config, whole("input", 256, false, "input_lengths", "scales"), null);
        final PiperModel own = model.withConfig(config, onnx);
        final PiperEngine.Output out = new PiperEngine.Output() {
            @Override
            public void word(int position, int length, int frame) {
            }

            @Override
            public boolean audio(byte[] pcm) {
                return true;
            }
        };
        final PiperEngine before = new PiperEngine();
        assertTrue(before.synthesize(own, "Battery on", PHONEMIZER, null, new PiperEngine.Params(), out) > 0);
        final File saved = new File(onnx.getParentFile(), PiperEngine.LEVEL_FILE);
        settled(before);
        assertTrue(saved.isFile());

        final PiperEngine after = new PiperEngine();
        after.knowLevel(own);
        assertEquals(before.mVoiceLevel.get(config.key), after.mVoiceLevel.get(config.key));

        // A voice deleted while it speaks does not come back as a folder with this file.
        Files.delete(saved.toPath());
        Files.delete(onnx.toPath());
        Files.delete(onnx.getParentFile().toPath());
        final PiperEngine deleted = new PiperEngine();
        assertTrue(deleted.synthesize(own, "Battery on", PHONEMIZER, null, new PiperEngine.Params(), out) > 0);
        settled(deleted);
        assertTrue(!onnx.getParentFile().exists());
    }

    /** Waits for what the loader thread was given so far. */
    private static void settled(PiperEngine engine) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        engine.runOnLoader(done::countDown);
        assertTrue(done.await(10, TimeUnit.SECONDS));
    }

    /** A second Pocket voice says a sentence as it loads; a request for the first must not wait for that. */
    @Test
    public void loadingAVoiceDoesNotHoldUpSpeech() throws Exception {
        final PiperEngine engine = new PiperEngine();
        final File[] models = {pocketFiles(), pocketFiles()};
        for (File model : models) { // the same model bytes: one runtime for both
            Files.write(new File(model.getParentFile(), PiperVoiceStore.SOURCE_FILE).toPath(),
                    "0123456789abcdef0123456789abcdef\n".getBytes(StandardCharsets.UTF_8));
        }
        final PiperModel first = engine.loadNow("a", models[0],
                fixture("en_US-pocket_alba-medium", "pocket_alba.onnx.json"));
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        duringRun = () -> {
            running.countDown();
            try {
                go.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        engine.preload("b", models[1], fixture("en_US-pocket_other-medium", "pocket_alba.onnx.json"));
        assertTrue(running.await(10, TimeUnit.SECONDS));
        final PiperModel asked = CompletableFuture.supplyAsync(() -> engine.getLoaded("a"))
                .get(3, TimeUnit.SECONDS);
        go.countDown();
        assertSame(first, asked);
        final PiperModel second = engine.awaitLoaded("b", 10_000, null);
        assertTrue(second.sharesSessionWith(first));
    }

    /** A phone that keeps one voice: another one loading does not take away the piece prepared to speak next. */
    @Test
    public void aPreparedPieceKeepsItsVoice() throws Exception {
        final PiperEngine engine = new PiperEngine();
        engine.setMaxLoaded(1);
        final PiperVoiceConfig config = fixture("en_US-pocket_alba-medium", "pocket_alba.onnx.json");
        final PiperModel first = engine.loadNow("a", pocketFiles(), config);
        final int[] bytes = {0};
        final PiperEngine.Output out = new PiperEngine.Output() {
            @Override
            public void word(int position, int length, int frame) {
            }

            @Override
            public boolean audio(byte[] pcm) {
                bytes[0] += pcm.length;
                return true;
            }
        };
        final PiperEngine.Prepared next = engine.prepare(first, LONG, PHONEMIZER, null, new PiperEngine.Params());
        engine.loadNow("b", pocketFiles(), config);
        final int frames = engine.play(next, out, null);
        assertTrue(frames > 0);
        assertEquals(2 * frames, bytes[0]);
        assertEquals(frames, engine.synthesize(first, LONG, PHONEMIZER, null, new PiperEngine.Params(), out));
        // Spoken or dropped, it no longer holds its place.
        engine.discard(engine.prepare(first, LONG, PHONEMIZER, null, new PiperEngine.Params()));
        engine.loadNow("c", pocketFiles(), config);
        assertTrue(first.isClosed());
    }

    /** The Pocket runtime over small graphs: a flow that counts its steps and a decoder that carries its state. */
    private PiperModel pocket() throws Exception {
        return PiperModel.load(pocketFiles(), fixture("en_US-pocket_alba-medium", "pocket_alba.onnx.json"), 1);
    }

    private File pocketFiles() throws Exception {
        final File dir = folder.newFolder();
        final org.json.JSONObject meta = new org.json.JSONObject(new String(Files.readAllBytes(
                Paths.get("test", "resources", "pocket_meta.json")), StandardCharsets.UTF_8));
        meta.put("layers", 1).put("kv_heads", 1).put("head_dim", 2);
        meta.getJSONObject("stream_decoder").put("state_size", 4);
        Files.write(new File(dir, Pocket.META).toPath(), meta.toString().getBytes(StandardCharsets.UTF_8));
        Files.copy(Paths.get("test", "resources", "pocket_tokenizer.json"), new File(dir, Pocket.TOKENIZER).toPath());
        Files.write(new File(dir, Pocket.VOICE).toPath(), new byte[] {0, 0x3c, 0, 0x40, 0, 0x3c, 0, 0x42});
        Files.createFile(new File(dir, Pocket.DECODER).toPath()); // its config lists it, and it loads with all or not at all
        OrtEnvironment.MODELS.put("model.onnx", graph(Arrays.asList("tokens", "latent", "noise", "past", "offset"),
                Arrays.asList("next", "eos", "present"), in -> {
                    final int positions = (int) in.get("past").getInfo().getShape()[3];
                    final int tokens = (int) in.get("tokens").getInfo().getShape()[1];
                    final int more = Math.max(1, tokens);
                    final float[] past = in.get("past").getFloatBuffer().array();
                    final float[] present = new float[2 * 2 * (positions + more)];
                    System.arraycopy(past, 0, present, 0, 4);
                    present[2] = tokens > 0 ? 6 + 2 * tokens : past[2] - 1; // frames left to say
                    final float[] next = in.get("noise").getFloatBuffer().array();
                    next[0] = present[2];
                    return Arrays.asList(floats(next, 1, 32), floats(new float[] {present[2] > 0 ? -9 : 9}, 1, 1),
                            floats(present, 1, 2, 1, positions + more, 1, 2));
                }));
        OrtEnvironment.MODELS.put(Pocket.DECODER, graph(Arrays.asList("latents", "state", "offset"),
                Arrays.asList("audio", "state_out"), in -> {
                    final int n = (int) in.get("latents").getInfo().getShape()[1];
                    final float[] latents = in.get("latents").getFloatBuffer().array();
                    final float[] state = in.get("state").getFloatBuffer().array();
                    final float[] audio = new float[n * 1920];
                    for (int f = 0; f < n; f++) {
                        frame(audio, f * 1920, 1920, Math.max(0, latents[f * 32]) + state[0] % 3);
                        state[0]++;
                    }
                    return Arrays.asList(floats(audio, 1, 1, audio.length), floats(state, 1, 4));
                }));
        final File onnx = new File(dir, "model.onnx");
        Files.write(onnx.toPath(), new byte[16]);
        return onnx;
    }
}
