/*
 * Copyright (C) 2026 eSpeak NG contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.animeshahilya.espeakng.test;

import com.animeshahilya.espeakng.SpeechSynthesis;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The direct-engine callback the device tests kept re-declaring: counts
 * audio bytes and counts down a latch on completion. {@link #NOOP} is the
 * shared do-nothing instance for engines whose audio nobody asserts on.
 * (Tests that hash audio, stop synthesis mid-buffer, or collect word
 * boundaries keep their own callbacks - see PipelineSnapshotTest,
 * SynthesisStopTest and WordBoundaryTest.)
 */
public class RecordingCallback implements SpeechSynthesis.SynthReadyCallback {
    public static final RecordingCallback NOOP = new RecordingCallback();

    public final AtomicInteger audioBytes = new AtomicInteger(0);
    public volatile CountDownLatch latch = new CountDownLatch(1);

    /** Zeroes the counter and arms a fresh latch for the next utterance. */
    public void reset() {
        audioBytes.set(0);
        latch = new CountDownLatch(1);
    }

    @Override
    public void onSynthDataReady(byte[] audioData) {
        if (audioData != null) {
            audioBytes.addAndGet(audioData.length);
        }
    }

    @Override
    public void onSynthDataComplete() {
        final CountDownLatch current = latch;
        if (current != null) {
            current.countDown();
        }
    }

    @Override
    public void onSynthWordBoundary(int textPosition, int textLength, int markerInFrames) {
    }
}
