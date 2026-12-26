package com.animeshahilya.espeakng.piper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;

/** "Fuller voice sound": the same numbers as the add-on's nv_voice_tone, see testNaturalUnit.py. */
public class VoiceToneTest {
    private static final float[] TONE = {4f, 1.5f, -2f, 3f, -4f, -1f};

    /** 0.5 s of a buzz with a soft second half: what testNaturalUnit.py feeds the add-on. */
    private static float[] buzz() {
        final float[] out = new float[11025];
        for (int i = 0; i < out.length; i++) {
            out[i] = ((i * 7919 % 200) / 100f - 1f) * (i < 5512 ? 0.3f : 0.06f);
        }
        return out;
    }

    private static double[] run(float[] tone, float[] audio, double rms) {
        final VoiceTone filter = new VoiceTone(tone, 22050);
        final double[] out = new double[audio.length];
        filter.level(rms);
        for (int i = 0; i < out.length; i++) {
            out[i] = filter.next(audio[i]);
        }
        return out;
    }

    private static double db(double[] audio, int from, int to) {
        double sum = 0;
        for (int i = from; i < to; i++) {
            sum += audio[i] * audio[i];
        }
        return 10 * Math.log10(sum / (to - from));
    }

    @Test
    public void saysWhatTheAddOnSays() {
        final double[] out = run(TONE, buzz(), 0.15);
        assertArrayEquals(EXPECTED, new double[] {out[100], out[3000], out[5000], out[8000], out[11000]}, 1e-4);
    }

    /** No filters: loud sounds stay, soft ones come up by at most 4 dB, breath and silence by nothing. */
    @Test
    public void liftsSoftSoundsOnly() {
        final float[] flat = new float[VoiceTone.NUMBERS];
        final float[] sine = new float[22050];
        for (int i = 0; i < sine.length; i++) {
            sine[i] = (float) (Math.sin(i * 0.2) * (i < 11025 ? 0.4 : 0.04));
        }
        final double[] out = run(flat, sine, 0.15);
        assertEquals(20 * Math.log10(0.4 / Math.sqrt(2)), db(out, 6000, 11025), 0.1);
        assertEquals(20 * Math.log10(0.04 / Math.sqrt(2)) + 4, db(out, 18000, 22050), 0.1);
        final float[] breath = new float[8000];
        for (int i = 0; i < breath.length; i++) {
            breath[i] = (float) (Math.sin(i * 0.9) * 0.005);
        }
        assertEquals(20 * Math.log10(0.005 / Math.sqrt(2)), db(run(flat, breath, 0.15), 2000, 8000), 0.1);
    }

    /** The trims go by the voice's own sound, so the switch never changes what is cut. */
    @Test
    public void processTrimsTheSame() {
        final float[] audio = new float[22050];
        final java.util.Random noise = new java.util.Random(1);
        for (int i = 0; i < audio.length; i++) {
            audio[i] = (float) (i < 7000 ? noise.nextGaussian() * 0.012 : 0.3 * Math.sin(i * 0.2));
        }
        final PiperAudio.Pcm plain = PiperAudio.process(audio, 1f, 22050, true, true, 0, 0, false, null);
        final PiperAudio.Pcm fuller = PiperAudio.process(audio, 1f, 22050, true, true, 0, 0, false,
                new VoiceTone(TONE, 22050));
        assertEquals(plain.trimmedLead, fuller.trimmedLead);
        assertEquals(plain.samples.length, fuller.samples.length);
        assertTrue(!Arrays.equals(plain.samples, fuller.samples));
    }

    /** Every voice offered has numbers, all of them gentle. */
    @Test
    public void everyKeptVoiceIsMeasured() throws Exception {
        final Map<String, float[]> tones = VoiceTone.parse(read("assets/piper/voice_tone.json"));
        for (float[] tone : tones.values()) {
            for (int i = 0; i < VoiceTone.NUMBERS; i++) {
                assertTrue(Math.abs(tone[i]) <= 4);
            }
        }
        final JSONObject kept = new JSONObject(read("assets/piper/kept_voices.json"));
        for (Iterator<String> it = kept.keys(); it.hasNext(); ) {
            final org.json.JSONArray keys = kept.getJSONArray(it.next());
            for (int i = 0; i < keys.length(); i++) {
                assertTrue(keys.getString(i), tones.containsKey(keys.getString(i)));
            }
        }
    }

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }

    private static final double[] EXPECTED = {0.076068, -0.302187, -0.299869, -0.074135, -0.084467};
}
