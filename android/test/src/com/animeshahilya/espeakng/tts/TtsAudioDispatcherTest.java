/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.tts;

import com.animeshahilya.espeakng.piper.PiperEngine;
import com.animeshahilya.espeakng.text.TextOffsetMap;
import com.animeshahilya.espeakng.tts.TtsAudioDispatcher;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class TtsAudioDispatcherTest {

    private static class RecordingSink implements TtsAudioDispatcher.AudioSink {
        final int maxBufferSize;
        final List<byte[]> writtenChunks = new ArrayList<>();
        final List<int[]> wordBoundaries = new ArrayList<>(); // [marker, start, end]
        boolean doneCalled = false;
        int errorCode = -1;
        int nextAudioReturn = 0; // 0 = SUCCESS

        RecordingSink(int maxBufferSize) {
            this.maxBufferSize = maxBufferSize;
        }

        @Override
        public int getMaxBufferSize() {
            return maxBufferSize;
        }

        @Override
        public int audioAvailable(byte[] buffer, int offset, int length) {
            if (nextAudioReturn != 0) {
                return nextAudioReturn;
            }
            byte[] copy = new byte[length];
            System.arraycopy(buffer, offset, copy, 0, length);
            writtenChunks.add(copy);
            return 0;
        }

        @Override
        public void rangeStart(int markerInFrames, int start, int end) {
            wordBoundaries.add(new int[] { markerInFrames, start, end });
        }

        @Override
        public void done() {
            doneCalled = true;
        }

        @Override
        public void error(int errorCode) {
            this.errorCode = errorCode;
        }
    }

    @Test
    public void splitsLargeAudioBuffersAccordingToMaxBufferSize() {
        RecordingSink sink = new RecordingSink(512);
        AtomicBoolean isStopped = new AtomicBoolean(false);
        AtomicBoolean callbackDone = new AtomicBoolean(false);

        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Hello world", 0, "Hello world".length(),
                isStopped, callbackDone, null
        );

        byte[] pcm = new byte[1500]; // Should split into 512 + 512 + 476
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (byte) (i % 128);
        }

        assertTrue(dispatcher.writeAudio(pcm));
        assertEquals(3, sink.writtenChunks.size());
        assertEquals(512, sink.writtenChunks.get(0).length);
        assertEquals(512, sink.writtenChunks.get(1).length);
        assertEquals(476, sink.writtenChunks.get(2).length);
        assertEquals(750, dispatcher.getRequestFrames()); // 1500 bytes = 750 16-bit frames
    }

    @Test
    public void abortsImmediatelyAndTriggersCallbackWhenAudioSinkRejectsData() {
        RecordingSink sink = new RecordingSink(512);
        sink.nextAudioReturn = -1; // Simulate audioAvailable failure
        AtomicBoolean isStopped = new AtomicBoolean(false);
        AtomicBoolean callbackDone = new AtomicBoolean(false);
        AtomicBoolean abortRan = new AtomicBoolean(false);

        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Hello", 0, 5,
                isStopped, callbackDone, () -> abortRan.set(true)
        );

        assertFalse(dispatcher.writeAudio(new byte[100]));
        assertTrue(dispatcher.isStopped());
        assertTrue(isStopped.get());
        assertTrue(abortRan.get());

        // Subsequent writes should be refused without touching sink
        assertFalse(dispatcher.writeAudio(new byte[100]));
    }

    @Test
    public void correctlyConvertsCodePointsToUtf16IndicesWithSurrogates() {
        // "A" (1 cp, 1 char), "😀" (1 cp, 2 chars), "B" (1 cp, 1 char)
        String text = "A\uD83D\uDE00B";
        RecordingSink sink = new RecordingSink(512);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, text, 0, text.length(),
                null, null, null
        );

        assertEquals(0, dispatcher.codePointToOffset(0)); // 'A'
        assertEquals(1, dispatcher.codePointToOffset(1)); // start of emoji
        assertEquals(3, dispatcher.codePointToOffset(2)); // 'B'
        assertEquals(4, dispatcher.codePointToOffset(3)); // end of string
    }

    @Test
    public void remapsWordBoundariesThroughTextOffsetMapAndChunkBase() {
        // Original text: "Dr. Smith" (9 chars)
        // Normalized: "Doctor Smith" (12 chars)
        TextOffsetMap map = TextOffsetMap.diff("Dr. Smith", "Doctor Smith");

        RecordingSink sink = new RecordingSink(512);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, map, "Doctor Smith", 0, "Dr. Smith".length(),
                null, null, null
        );

        // eSpeak reports word boundary for "Smith": textPosition 8 (1-based code point in "Doctor Smith")
        // "Doctor " is 7 chars. "Smith" starts at index 7 (0-based code point 7 -> textPosition 8)
        // Length 5 ("Smith"). Pre-audio ranges wait for the first audio chunk.
        dispatcher.dispatchWordBoundary(8, 5, 100);
        assertTrue(sink.wordBoundaries.isEmpty());
        assertTrue(dispatcher.writeAudio(new byte[100]));

        assertEquals(1, sink.wordBoundaries.size());
        int[] boundary = sink.wordBoundaries.get(0);
        assertEquals(100, boundary[0]); // frame
        assertEquals(4, boundary[1]);   // mapped start in "Dr. Smith": index 4 ("Smith")
        assertEquals(9, boundary[2]);   // mapped end: index 9
    }

    /** 日本語を読む said as "ニホンゴヲ ヨム ": each word is known by where it was written. */
    @Test
    public void placesWordsSaidInOtherWords() {
        RecordingSink sink = new RecordingSink(512);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "A: 日本語を読む", 0, 9, null, null, null);
        dispatcher.writeAudio(new byte[100]);
        dispatcher.setChunkContext(3, 0);
        dispatcher.setPlaces(new int[] {0, 0, 0, 0, 0, 0, 4, 4, 4, 6});
        dispatcher.dispatchWordBoundary(1, 5, 0);
        dispatcher.dispatchWordBoundary(7, 2, 50);
        assertEquals("[3, 7]", java.util.Arrays.toString(java.util.Arrays.copyOfRange(sink.wordBoundaries.get(0), 1, 3)));
        assertEquals("[7, 9]", java.util.Arrays.toString(java.util.Arrays.copyOfRange(sink.wordBoundaries.get(1), 1, 3)));
        // The next chunk is said as written again.
        dispatcher.setChunkContext(0, 0);
        dispatcher.dispatchWordBoundary(1, 1, 60);
        assertEquals(1, sink.wordBoundaries.get(2)[2]);
    }

    @Test
    public void clampsWordBoundariesToOriginalTextLength() {
        RecordingSink sink = new RecordingSink(512);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Extended spoken sentence", 0, 10,
                null, null, null
        );

        // Word boundary reporting beyond originalTextLength (10).
        // Pre-audio ranges wait for the first audio chunk.
        dispatcher.dispatchWordBoundary(1, 25, 0);
        assertTrue(sink.wordBoundaries.isEmpty());
        assertTrue(dispatcher.writeAudio(new byte[100]));

        assertEquals(1, sink.wordBoundaries.size());
        int[] boundary = sink.wordBoundaries.get(0);
        assertEquals(0, boundary[1]);
        assertEquals(10, boundary[2]); // Clamped to original length 10
    }

    @Test
    public void piperOutputAdapterRoutesAudioAndWordBoundaries() {
        RecordingSink sink = new RecordingSink(1024);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Hello world", 0, 11,
                null, null, null
        );
        PiperEngine.Output output = dispatcher.asPiperOutput(false);

        dispatcher.setChunkContext(0, 200); // 200 unit frame base

        byte[] pcm = new byte[200];
        assertTrue(output.audio(pcm));
        assertEquals(1, sink.writtenChunks.size());
        assertEquals(100, dispatcher.getRequestFrames());

        output.word(1, 5, 50); // "Hello", frame 50 -> total 200 + 50 = 250
        assertEquals(1, sink.wordBoundaries.size());
        assertEquals(250, sink.wordBoundaries.get(0)[0]);
        assertEquals(0, sink.wordBoundaries.get(0)[1]);
        assertEquals(5, sink.wordBoundaries.get(0)[2]);

        assertFalse(output.stopped());
        dispatcher.setStopped(true);
        assertTrue(output.stopped());
        assertFalse(output.audio(pcm));
    }

    @Test
    public void preAudioRangesAreStashedAndFlushedInOrder() {
        RecordingSink sink = new RecordingSink(1024);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Hello world", 0, 11,
                null, null, null
        );
        // Before any audio flows the framework drops ranges: they wait here.
        dispatcher.dispatchWordBoundary(1, 5, 0); // "Hello" at frame 0
        dispatcher.dispatchWordBoundary(7, 5, 50); // "world" at frame 50
        assertTrue(sink.wordBoundaries.isEmpty());

        assertTrue(dispatcher.writeAudio(new byte[200]));
        assertEquals(2, sink.wordBoundaries.size());
        assertArrayEquals(new int[] {0, 0, 5}, sink.wordBoundaries.get(0));
        assertArrayEquals(new int[] {50, 6, 11}, sink.wordBoundaries.get(1));
    }

    @Test
    public void rangesWithoutAudioAreDroppedOnFinish() {
        RecordingSink sink = new RecordingSink(1024);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Hello", 0, 5,
                null, null, null
        );
        dispatcher.dispatchWordBoundary(1, 5, 0);
        dispatcher.finish();
        assertTrue(sink.doneCalled);
        assertTrue(sink.wordBoundaries.isEmpty());
    }

    @Test
    public void finishAndErrorAreTerminalAndIdempotent() {
        RecordingSink sink = new RecordingSink(512);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Test", 0, 4,
                null, null, null
        );

        dispatcher.finish();
        assertTrue(sink.doneCalled);
        assertTrue(dispatcher.isDone());

        // Second finish or error does not re-trigger sink
        dispatcher.finish();
        dispatcher.reportError(-1);
        assertEquals(-1, sink.errorCode);
    }

    @Test
    public void reportErrorDeliversDoneSoTheClientUtteranceTerminates() {
        // The framework dispatches error() only from done(), and rescues a
        // missing done() only after start(): an error with no done() (the
        // pre-start paths) left the client's utterance hanging forever.
        RecordingSink sink = new RecordingSink(512);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Test", 0, 4,
                null, null, null
        );

        dispatcher.reportError(-7);
        assertEquals(-7, sink.errorCode);
        assertTrue(sink.doneCalled);
        assertTrue(dispatcher.isDone());

        // And finish() afterwards must not deliver a second done().
        sink.doneCalled = false;
        dispatcher.finish();
        assertFalse(sink.doneCalled);
    }

    @Test
    public void writeAudioClampsOutOfRangeSliceInsteadOfThrowing() {
        RecordingSink sink = new RecordingSink(512);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Hello", 0, 5,
                null, null, null
        );
        byte[] pcm = new byte[100];
        // Length far beyond the array: clamped, never throws, frames counted once.
        assertTrue(dispatcher.writeAudio(pcm, 0, 10000));
        assertEquals(50, dispatcher.getRequestFrames());
        // Offset beyond the array: empty slice, no audio, no crash.
        assertTrue(dispatcher.writeAudio(pcm, 1000, 10));
    }

    @Test
    public void writeAudioKeepsSixteenBitAlignment() {
        RecordingSink sink = new RecordingSink(7);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, null, null, "Hello world", 0, 11,
                null, null, null
        );
        byte[] pcm = new byte[20];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (byte) i;
        }
        assertTrue(dispatcher.writeAudio(pcm, 0, pcm.length));
        int total = 0;
        for (byte[] chunk : sink.writtenChunks) {
            // No chunk (except possibly the final odd tail, which is dropped)
            // splits a 16-bit sample.
            assertEquals(0, chunk.length % 2);
            total += chunk.length;
        }
        assertEquals(20, total);
    }

    /** "Sound enhancement" is made for eSpeak: a natural voice's sound passes as it is, with no fade after it. */
    @Test
    public void enhancerLeavesNaturalVoicesAlone() {
        final RecordingSink sink = new RecordingSink(512);
        final TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(sink,
                new AudioOptimizer(22050, "full", true, true, true, true, true, true, true, 175, false),
                null, "Hello", 0, 5, null, null, null);
        final byte[] pcm = new byte[400];
        java.util.Arrays.fill(pcm, (byte) 40);
        assertTrue(dispatcher.asPiperOutput(true).audio(pcm.clone()));
        assertFalse(java.util.Arrays.equals(pcm, sink.writtenChunks.get(0)));
        assertTrue(dispatcher.asPiperOutput(false).audio(pcm.clone()));
        assertArrayEquals(pcm, sink.writtenChunks.get(1));
        dispatcher.finish();
        assertEquals(2, sink.writtenChunks.size());
    }

    @Test
    public void trailingFadeFlushedOnFinishWhenAudioEndsAbruptly() {
        RecordingSink sink = new RecordingSink(512);
        AudioOptimizer optimizer = new AudioOptimizer(22050, "custom",
                false, false, false, false, true, false, false, 175, false);

        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, optimizer, null, "Hello", 0, 5,
                null, null, null
        );

        byte[] pcm = new byte[200];
        for (int i = 0; i < pcm.length; i += 2) {
            short val = 12000;
            pcm[i] = (byte) (val & 0xFF);
            pcm[i + 1] = (byte) ((val >> 8) & 0xFF);
        }
        assertTrue(dispatcher.writeAudio(pcm));
        assertEquals(1, sink.writtenChunks.size());

        // Calling finish() must flush a trailing fade-out chunk before done()
        dispatcher.finish();
        assertTrue(sink.doneCalled);
        assertEquals(2, sink.writtenChunks.size());

        byte[] tail = sink.writtenChunks.get(1);
        assertEquals(AudioOptimizer.DECLICK_FADE_SAMPLES * 2, tail.length);
        int lastSampleIdx = (AudioOptimizer.DECLICK_FADE_SAMPLES - 1) * 2;
        short lastTailSample = (short) (((tail[lastSampleIdx + 1] & 0xFF) << 8) | (tail[lastSampleIdx] & 0xFF));
        assertEquals(0, lastTailSample);
    }

    @Test
    public void trailingFadeFlushedOnSetStopped() {
        RecordingSink sink = new RecordingSink(512);
        AudioOptimizer optimizer = new AudioOptimizer(22050, "custom",
                false, false, false, false, true, false, false, 175, false);

        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, optimizer, null, "Hello", 0, 5,
                null, null, null
        );

        byte[] pcm = new byte[200];
        for (int i = 0; i < pcm.length; i += 2) {
            short val = 12000;
            pcm[i] = (byte) (val & 0xFF);
            pcm[i + 1] = (byte) ((val >> 8) & 0xFF);
        }
        assertTrue(dispatcher.writeAudio(pcm));
        assertEquals(1, sink.writtenChunks.size());

        // Stopping mid-utterance flushes trailing fade
        dispatcher.setStopped(true);
        assertEquals(2, sink.writtenChunks.size());

        // Calling finish() later does not flush duplicate trailing fade
        dispatcher.finish();
        assertEquals(2, sink.writtenChunks.size());
    }

    @Test
    public void trailingFadeRespectsMaxBufferSize() {
        RecordingSink sink = new RecordingSink(32); // Max buffer size smaller than 128-byte tail
        AudioOptimizer optimizer = new AudioOptimizer(22050, "custom",
                false, false, false, false, true, false, false, 175, false);

        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, optimizer, null, "Hello", 0, 5,
                null, null, null
        );

        byte[] pcm = new byte[64];
        for (int i = 0; i < pcm.length; i += 2) {
            short val = 12000;
            pcm[i] = (byte) (val & 0xFF);
            pcm[i + 1] = (byte) ((val >> 8) & 0xFF);
        }
        assertTrue(dispatcher.writeAudio(pcm));

        dispatcher.finish();
        assertTrue(sink.doneCalled);
        for (byte[] chunk : sink.writtenChunks) {
            assertTrue("Chunk size must not exceed max buffer size", chunk.length <= 32);
            assertEquals("Chunk length must be 16-bit aligned", 0, chunk.length % 2);
        }
    }

    @Test
    public void setStoppedBeforeAnyAudioDoesNotFlushSpuriousTail() {
        RecordingSink sink = new RecordingSink(512);
        AudioOptimizer optimizer = new AudioOptimizer(22050, "custom",
                false, false, false, false, true, false, false, 175, false);

        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                sink, optimizer, null, "Hello", 0, 5,
                null, null, null
        );

        dispatcher.setStopped(true);
        assertEquals(0, sink.writtenChunks.size());

        dispatcher.finish();
        assertTrue(sink.doneCalled);
        assertEquals(0, sink.writtenChunks.size());
    }

    @Test
    public void concurrentSetStoppedDuringWriteAudioNeverRacesOrDuplicatesTail() throws Exception {
        final java.util.concurrent.CountDownLatch inAudio = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch allowProceed = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger concurrentCalls = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger active = new java.util.concurrent.atomic.AtomicInteger();
        final List<byte[]> written = java.util.Collections.synchronizedList(new ArrayList<>());

        TtsAudioDispatcher.AudioSink blockingSink = new TtsAudioDispatcher.AudioSink() {
            @Override public int getMaxBufferSize() { return 64; }
            @Override public int audioAvailable(byte[] buffer, int offset, int length) {
                if (active.incrementAndGet() > 1) {
                    concurrentCalls.incrementAndGet();
                }
                try {
                    byte[] copy = new byte[length];
                    System.arraycopy(buffer, offset, copy, 0, length);
                    written.add(copy);
                    if (written.size() == 1) {
                        inAudio.countDown();
                        try {
                            allowProceed.await(2, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                    }
                    return 0;
                } finally {
                    active.decrementAndGet();
                }
            }
            @Override public void rangeStart(int markerInFrames, int start, int end) {}
            @Override public void done() {}
            @Override public void error(int errorCode) {}
        };

        AudioOptimizer optimizer = new AudioOptimizer(22050, "custom",
                false, false, false, false, true, false, false, 175, false);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                blockingSink, optimizer, null, "Hello", 0, 5, null, null, null);

        byte[] pcm = new byte[256];
        for (int i = 0; i < pcm.length; i += 2) {
            short val = 10000;
            pcm[i] = (byte) (val & 0xFF);
            pcm[i + 1] = (byte) ((val >> 8) & 0xFF);
        }

        final AtomicBoolean writeResult = new AtomicBoolean(true);
        Thread synth = new Thread(() -> writeResult.set(dispatcher.writeAudio(pcm)));
        synth.start();
        assertTrue(inAudio.await(2, java.util.concurrent.TimeUnit.SECONDS));

        // Binder stop arrives while writeAudio is inside audioAvailable: must return immediately
        // without blocking or calling audioAvailable/optimizer concurrently.
        long t0 = System.nanoTime();
        dispatcher.setStopped(true);
        long stopElapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue("setStopped must not block waiting for audioAvailable", stopElapsedMs < 500);

        allowProceed.countDown();
        synth.join(2000);
        assertFalse(writeResult.get());
        assertEquals("audioAvailable must never execute concurrently", 0, concurrentCalls.get());
        // First chunk (64 bytes) + one trailing fade (128 bytes across 64-byte chunks -> 3 chunks total)
        assertEquals(3, written.size());
        dispatcher.finish();
        assertEquals(3, written.size());
    }

    @Test
    public void sinkRejectionAfterAudioStartedSkipsTrailingFade() {
        final java.util.concurrent.atomic.AtomicInteger audioCalls = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger abortCalls = new java.util.concurrent.atomic.AtomicInteger();

        TtsAudioDispatcher.AudioSink rejectingSink = new TtsAudioDispatcher.AudioSink() {
            @Override public int getMaxBufferSize() { return 64; }
            @Override public int audioAvailable(byte[] buffer, int offset, int length) {
                return audioCalls.incrementAndGet() == 1 ? 0 : -1;
            }
            @Override public void rangeStart(int markerInFrames, int start, int end) {}
            @Override public void done() {}
            @Override public void error(int errorCode) {}
        };

        AudioOptimizer optimizer = new AudioOptimizer(22050, "custom",
                false, false, false, false, true, false, false, 175, false);
        TtsAudioDispatcher dispatcher = new TtsAudioDispatcher(
                rejectingSink, optimizer, null, "Hello", 0, 5, null, null, abortCalls::incrementAndGet);

        byte[] pcm = new byte[256];
        for (int i = 0; i < pcm.length; i += 2) {
            short val = 10000;
            pcm[i] = (byte) (val & 0xFF);
            pcm[i + 1] = (byte) ((val >> 8) & 0xFF);
        }

        assertFalse(dispatcher.writeAudio(pcm));
        assertTrue(dispatcher.isStopped());
        assertEquals(1, abortCalls.get());
        // Chunk 0 succeeded, chunk 1 was rejected; finally must not flush trailing fade back to rejecting sink.
        assertEquals(2, audioCalls.get());
    }
}
