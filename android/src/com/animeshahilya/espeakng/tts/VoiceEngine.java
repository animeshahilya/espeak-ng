/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.tts;

/**
 * An engine the service stops and trims with the others ({@link VoiceEngineRegistry}).
 * Which one speaks a text is decided in TtsService and {@link RunPlan}.
 */
public interface VoiceEngine {

    /** Unique identifier for this engine (e.g. "espeak", "piper"). */
    String getId();

    /** Aborts active speech synthesis immediately. */
    void onStop();

    /** Evicts in-memory caches or models under system memory pressure. */
    void onTrimMemory(int level);
}


