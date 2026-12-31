/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.piper;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * "Fuller voice sound": five gentle filters that bring a natural voice half
 * way to the average tone of human speech, at most 4 dB each, then its soft
 * sounds up to 4 dB nearer to its loud ones. Every voice has its own numbers
 * (voice_tone.json, measured by scratch/voice-eval; docs/natural-voices.md):
 * some are thin, some hollow, some too bright. The add-on's nv_voice_tone
 * (natural.c) does the same.
 *
 * <p>An instance keeps the filters' state, so the pieces of one chunk join as
 * one signal: one instance per chunk.
 */
public final class VoiceTone {
    private static final String TAG = "VoiceTone";
    static final String ASSET = "piper/voice_tone.json";
    /** The filters' gains and the loudness they cost or add, all in dB. */
    static final int NUMBERS = 6;
    private static final double[] HZ = {180, 600, 1500, 3500, 6500};
    private static final double PEAK_Q = 0.8;
    /** Loud sounds' envelope over the speech level; softer ones are lifted by a third of what they lack. */
    private static final double LOUD = 2.0;
    private static final double LIFT_SHARE = 0.33;
    private static final double MAX_LIFT = 1.584893; // 4 dB
    /** Under this share of loud it is breath or hiss: not lifted. */
    private static final double QUIET = 0.03;
    private static final int LIFT_EVERY = 32;

    private static volatile Map<String, float[]> sVoices;

    /** The voice's numbers, or null: switched off, a voice nobody measured, or another of its speakers. */
    public static float[] of(Context context, SharedPreferences prefs, PiperVoiceConfig config, int speakerId) {
        if (!prefs.getBoolean(PiperVoiceStore.PREF_FULLER_SOUND, true)
                || speakerId >= 0 && speakerId != config.defaultSpeakerId) {
            return null;
        }
        Map<String, float[]> voices = sVoices;
        if (voices == null) {
            try {
                voices = parse(PiperCatalog.readAsset(context, ASSET));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Voice tones unavailable", e);
                voices = Collections.emptyMap();
            }
            sVoices = voices;
        }
        return voices.get(config.key);
    }

    static Map<String, float[]> parse(String json) throws JSONException {
        final JSONObject root = new JSONObject(json);
        final Map<String, float[]> out = new HashMap<>();
        for (Iterator<String> it = root.keys(); it.hasNext(); ) {
            final String key = it.next();
            final JSONArray numbers = root.getJSONArray(key);
            final float[] tone = new float[NUMBERS];
            for (int i = 0; i < NUMBERS; i++) {
                tone[i] = (float) numbers.getDouble(i);
            }
            out.put(key, tone);
        }
        return out;
    }

    private final double[] b0 = new double[5], b1 = new double[5], b2 = new double[5];
    private final double[] a1 = new double[5], a2 = new double[5];
    private final double[] s1 = new double[5], s2 = new double[5];
    private final double makeup, rise, fall, glide;
    private double loud;
    private double envelope;
    private double lift;
    private double target;
    private int until;

    VoiceTone(float[] tone, int sampleRate) {
        final int rate = Math.max(8000, sampleRate);
        for (int f = 0; f < 5; f++) {
            final double a = Math.pow(10, tone[f] / 40);
            final double w = 2 * Math.PI * Math.min(HZ[f], 0.45 * rate) / rate;
            final double cos = Math.cos(w);
            final double sin = Math.sin(w);
            final double a0;
            if (f > 0 && f < 4) {
                final double q = sin / (2 * PEAK_Q);
                a0 = 1 + q / a;
                b0[f] = (1 + q * a) / a0;
                b1[f] = a1[f] = -2 * cos / a0;
                b2[f] = (1 - q * a) / a0;
                a2[f] = (1 - q / a) / a0;
            } else { // the low shelf, and the high one its mirror image
                final double side = f == 0 ? 1 : -1;
                final double q = Math.sqrt(2 * a) * sin;
                final double up = a + 1;
                final double down = side * (a - 1);
                a0 = up + down * cos + q;
                b0[f] = a * (up - down * cos + q) / a0;
                b1[f] = 2 * side * a * ((a - 1) - side * up * cos) / a0;
                b2[f] = a * (up - down * cos - q) / a0;
                a1[f] = -2 * side * ((a - 1) + side * up * cos) / a0;
                a2[f] = (up + down * cos - q) / a0;
            }
        }
        makeup = Math.pow(10, tone[5] / 20);
        rise = 1 - Math.exp(-1 / (0.010 * rate));
        fall = 1 - Math.exp(-1 / (0.120 * rate));
        glide = 1 - Math.exp(-1 / (0.020 * rate));
    }

    /** Before each piece: the speech level (RMS) its loudness is set from. */
    void level(double rms) {
        loud = LOUD * rms;
        until = 0;
    }

    double next(double sample) {
        double y = sample;
        // Unrolled 5-biquad cascade to eliminate loop/index overhead on every audio sample.
        double x = y; y = b0[0] * x + s1[0]; s1[0] = b1[0] * x - a1[0] * y + s2[0]; s2[0] = b2[0] * x - a2[0] * y;
        x = y; y = b0[1] * x + s1[1]; s1[1] = b1[1] * x - a1[1] * y + s2[1]; s2[1] = b2[1] * x - a2[1] * y;
        x = y; y = b0[2] * x + s1[2]; s1[2] = b1[2] * x - a1[2] * y + s2[2]; s2[2] = b2[2] * x - a2[2] * y;
        x = y; y = b0[3] * x + s1[3]; s1[3] = b1[3] * x - a1[3] * y + s2[3]; s2[3] = b2[3] * x - a2[3] * y;
        x = y; y = b0[4] * x + s1[4]; s1[4] = b1[4] * x - a1[4] * y + s2[4]; s2[4] = b2[4] * x - a2[4] * y;
        final double size = Math.abs(y);
        envelope += (size > envelope ? rise : fall) * (size - envelope);
        if (until-- == 0) {
            until = LIFT_EVERY - 1;
            target = envelope < QUIET * loud || envelope >= loud ? 0
                    : Math.min(Math.pow(loud / envelope, LIFT_SHARE), MAX_LIFT) - 1;
        }
        lift += glide * (target - lift);
        return y * (1 + lift) * makeup;
    }
}
