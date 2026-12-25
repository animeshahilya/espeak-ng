package com.animeshahilya.espeakng.util;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** What a problem report holds, and above all what it does not (ProblemReporter). */
public class ProblemReporterTest {
    private static final String SPOKEN = "my bank balance is 500";

    private static Throwable at(Throwable t, String... frames) {
        final StackTraceElement[] out = new StackTraceElement[frames.length];
        for (int i = 0; i < frames.length; i++) {
            final int dot = frames[i].lastIndexOf('.');
            out[i] = new StackTraceElement(frames[i].substring(0, dot), frames[i].substring(dot + 1), "X.java", 7);
        }
        t.setStackTrace(out);
        return t;
    }

    @Test
    public void nothingSpokenIsInAReport() {
        final Throwable cause = at(new StringIndexOutOfBoundsException(SPOKEN), "java.lang.String.charAt",
                "com.animeshahilya.espeakng.text.Spelling$Letters.spell");
        final Throwable error = at(new IllegalStateException(SPOKEN, cause), "com.animeshahilya.espeakng.TtsService.planJob");
        assertEquals("StringIndexOutOfBoundsException in Spelling.spell", ProblemReporter.titleOf(error));
        assertEquals("text", ProblemReporter.areaOf(error));
        final String trace = ProblemReporter.traceOf(error);
        assertEquals("java.lang.IllegalStateException\n\tat com.animeshahilya.espeakng.TtsService.planJob(X.java:7)\n"
                + "Caused by: java.lang.StringIndexOutOfBoundsException\n\tat java.lang.String.charAt(X.java:7)\n"
                + "\tat com.animeshahilya.espeakng.text.Spelling$Letters.spell(X.java:7)", trace);
        assertFalse((ProblemReporter.titleOf(error) + trace).contains("bank"));
    }

    @Test
    public void anErrorOutsideOurCodeIsNamedByTheCallThatLedToIt() {
        final Throwable error = at(new RuntimeException("x", at(new IllegalArgumentException("y"), "java.util.A.b")),
                "com.animeshahilya.espeakng.piper.PiperEngine.render");
        assertEquals("IllegalArgumentException in PiperEngine.render", ProblemReporter.titleOf(error));
        assertEquals("natural", ProblemReporter.areaOf(error));
        assertEquals("OutOfMemoryError in A.b", ProblemReporter.titleOf(at(new OutOfMemoryError(), "java.util.A.b")));
        assertEquals("app", ProblemReporter.areaOf(at(new OutOfMemoryError(), "java.util.A.b")));
        assertEquals("OutOfMemoryError", ProblemReporter.titleOf(at(new OutOfMemoryError())));
    }

    @Test
    public void networkTroubleAndStopsAreNoProblem() {
        assertTrue(ProblemReporter.isExpected(new RuntimeException(new java.net.UnknownHostException("x"))));
        assertTrue(ProblemReporter.isExpected(new java.util.concurrent.CancellationException()));
        assertFalse(ProblemReporter.isExpected(new IllegalStateException()));
        final Exception loop = new Exception();
        loop.initCause(new Exception(loop)); // a chain that never ends
        assertFalse(ProblemReporter.isExpected(loop));
    }

    @Test
    public void aFreezeReadsOnlyTheMainThread() throws IOException {
        final String dump = "Subject: Input dispatching timed out " + SPOKEN + "\n\"Signal Catcher\" daemon\n  at a.B.c(B.java:1)\n\n"
                + "\"main\" prio=5 tid=1 Native\n  | group=\"main\"\n  at android.os.X.wait(Native method)\n"
                + "  - locked <0x1> (a b)\n  at com.animeshahilya.espeakng.TtsService.onStop(TtsService.java:9)\n\n\"other\"\n  at d.E.f(E.java:1)\n";
        assertEquals(Arrays.asList("at android.os.X.wait(Native method)",
                "at com.animeshahilya.espeakng.TtsService.onStop(TtsService.java:9)"),
                ProblemReporter.mainThread(new ByteArrayInputStream(dump.getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void aNativeCrashNoteNamesOurLibrary() {
        final ProblemReporter.NativeCrash ours = ProblemReporter.NativeCrash.ofNote("SIGBUS 0 1a2b 3c4d");
        assertEquals("Native crash SIGBUS in libttsespeak.so", ours.title());
        assertEquals("speech", ours.area());
        assertEquals("Native crash\n\tat system.0x0(Native Method)\n\tat libttsespeak.so.0x1a2b(Native Method)"
                + "\n\tat libttsespeak.so.0x3c4d(Native Method)", ours.trace());
        assertEquals("Native crash SIGABRT in system", ProblemReporter.NativeCrash.ofNote("SIGABRT 0 0").title());
        assertEquals("cut short or damaged", "Native crash ",
                ProblemReporter.NativeCrash.ofNote(SPOKEN).title());
    }

    // tombstone.proto, written by hand

    private static byte[] join(byte[]... parts) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p, 0, p.length);
        }
        return out.toByteArray();
    }

    private static byte[] varint(long v) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (; (v & ~0x7fL) != 0; v >>>= 7) {
            out.write((int) (v & 0x7f | 0x80));
        }
        out.write((int) v);
        return out.toByteArray();
    }

    private static byte[] number(int field, long v) {
        return join(varint(field << 3), varint(v));
    }

    private static byte[] bytes(int field, byte[] v) {
        return join(varint(field << 3 | 2), varint(v.length), v);
    }

    private static byte[] text(int field, String v) {
        return bytes(field, v.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] frame(long address, String function, String file) {
        return bytes(4, join(number(1, address), number(2, -1), text(4, function), text(6, file)));
    }

    @Test
    public void aNativeCrashSaysWhereAndNothingOfItsMemory() {
        final byte[] crashed = join(number(1, 42), text(2, SPOKEN), bytes(5, text(1, SPOKEN)),
                frame(0x1000, "abort", "/apex/com.android.runtime/lib64/bionic/libc.so"),
                frame(0x2abc, "", "/data/app/~~x==/com.animeshahilya.espeakng-y==/base.apk!libttsespeak.so"),
                frame(0x3000, "Java_x_y", "/data/app/~~x==/lib/arm64/libttsespeak.so"));
        final byte[] other = join(number(1, 7), frame(1, "other", "/libother.so"));
        final byte[] data = join(number(5, 41), number(6, 42), text(9, SPOKEN),
                bytes(10, join(number(1, 11), text(2, "SIGSEGV"))), text(14, SPOKEN),
                bytes(16, join(number(1, 7), bytes(2, other))), bytes(16, join(number(1, 42), bytes(2, crashed))),
                bytes(18, text(1, SPOKEN)));
        final ProblemReporter.NativeCrash crash = ProblemReporter.NativeCrash.read(data);
        assertEquals("Native crash SIGSEGV in libttsespeak.so", crash.title()); // no address: every build moves it
        assertEquals("speech", crash.area());
        assertEquals("Native crash\n\tat libc.so.abort(Native Method)\n\tat libttsespeak.so.0x2abc(Native Method)\n"
                + "\tat libttsespeak.so.Java_x_y(Native Method)", crash.trace());
        // Cut anywhere, it is read as far as it goes and never fails
        for (int n = 0; n < data.length; n++) {
            ProblemReporter.NativeCrash.read(Arrays.copyOf(data, n)).title();
        }
        assertEquals("Native crash ", new ProblemReporter.NativeCrash().title());
    }

    @Test
    public void repeatsAreCountedAndCrashesGoFirst() throws Exception {
        final Map<String, JSONObject> queue = new LinkedHashMap<>();
        for (int i = 0; i < ProblemReporter.MAX_QUEUE + 5; i++) {
            ProblemReporter.put(queue, "error", "app", "E" + i, "trace");
        }
        ProblemReporter.put(queue, "error", "app", "E3", "trace");
        assertEquals(ProblemReporter.MAX_QUEUE, queue.size());
        assertEquals(2, queue.get("error|app|E3").getInt("count"));
        ProblemReporter.put(queue, "crash", "app", "C", "trace");
        assertEquals(ProblemReporter.MAX_QUEUE, queue.size());
        assertTrue(queue.containsKey("crash|app|C"));
        assertFalse(queue.containsKey("error|app|E0"));
    }

    @Test
    public void aSendFitsWhatTheServerTakes() throws Exception {
        final char[] long6 = new char[6000];
        Arrays.fill(long6, '\u0915'); // three bytes each
        final Map<String, JSONObject> queue = new LinkedHashMap<>();
        for (int i = 0; i < 8; i++) {
            ProblemReporter.put(queue, "error", "app", "E" + i, new String(long6));
        }
        final List<JSONObject> all = new ArrayList<>(queue.values());
        final JSONObject body = ProblemReporter.batch(new JSONObject(), all);
        assertEquals(2, body.getJSONArray("problems").length());
        assertEquals(1, ProblemReporter.batch(new JSONObject(), all.subList(0, 1)).getJSONArray("problems").length());
    }

    @Test
    public void theBodyArrivesAsSent() throws Exception {
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            final StringBuilder got = new StringBuilder();
            final Thread one = new Thread(() -> {
                try (java.net.Socket s = server.accept()) {
                    while (got.indexOf("{\"a\":1}") < 0) {
                        got.append((char) s.getInputStream().read());
                    }
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                } catch (IOException e) {
                    got.append(e);
                }
            });
            one.start();
            assertEquals(200, ProblemReporter.post("http://127.0.0.1:" + server.getLocalPort() + "/problems/espeak",
                    "{\"a\":1}".getBytes(StandardCharsets.UTF_8)));
            one.join(5000);
            assertTrue(got.toString(), got.toString().startsWith("POST /problems/espeak HTTP/1.1"));
        }
    }
}
