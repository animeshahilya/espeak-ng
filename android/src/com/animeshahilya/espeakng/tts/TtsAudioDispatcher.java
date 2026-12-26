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

import android.speech.tts.SynthesisCallback;
import android.speech.tts.TextToSpeech;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified audio and word-boundary dispatcher for TTS synthesis.
 *
 * <p>Centralizes:
 * <ul>
 *   <li>Streaming PCM audio chunks split by {@code getMaxBufferSize()}</li>
 *   <li>AudioOptimizer DSP processing before audio transmission</li>
 *   <li>Translating synthesizer code point positions to UTF-16 text offsets</li>
 *   <li>Remapping offsets through {@link TextOffsetMap} to caller's original text</li>
 *   <li>Tracking running frame counts for word range synchronization</li>
 *   <li>Stopping and cooperative error/cancellation handling</li>
 * </ul>
 *
 * Pluggable TTS engines (eSpeak NG, Piper, future neural synthesizers) stream
 * their PCM data and word boundaries through this dispatcher, completely
 * deduplicating audio piping across engines.
 */
public final class TtsAudioDispatcher {
    private static final String TAG = "TtsAudioDispatcher";

    /**
     * Target sink for synthesized audio and word events.
     * Mirrors the essential methods of {@link SynthesisCallback} to allow JVM testing.
     */
    public interface AudioSink {
        int getMaxBufferSize();
        int audioAvailable(byte[] buffer, int offset, int length);
        void rangeStart(int markerInFrames, int start, int end);
        void done();
        void error(int errorCode);
    }

    /**
     * Adapts an Android framework {@link SynthesisCallback} into an {@link AudioSink}.
     */
    public static AudioSink fromSynthesisCallback(final SynthesisCallback callback) {
        if (callback == null) {
            return null;
        }
        return new AudioSink() {
            @Override
            public int getMaxBufferSize() {
                return callback.getMaxBufferSize();
            }

            @Override
            public int audioAvailable(byte[] buffer, int offset, int length) {
                return callback.audioAvailable(buffer, offset, length);
            }

            @Override
            public void rangeStart(int markerInFrames, int start, int end) {
                try {
                    callback.rangeStart(markerInFrames, start, end);
                } catch (Throwable ignored) {
                    // Word positions are a hint; the audio goes on without them.
                }
            }

            @Override
            public void done() {
                callback.done();
            }

            @Override
            public void error(int errorCode) {
                callback.error(errorCode);
            }
        };
    }

    private final AudioSink mSink;
    private final AudioOptimizer mOptimizer;
    private final TextOffsetMap mOffsetMap;
    private final String mSynthText;
    private final int mSynthTextOffset;
    private final int mOriginalTextLength;
    private final int mSynthTextCodePoints;
    private final AtomicBoolean mIsStopped;
    private final AtomicBoolean mCallbackDone;
    private final Runnable mOnAbort;

    private int mChunkBase = 0;
    private int[] mPlaces; // see setPlaces
    private long mUnitFrameBase = 0;
    private volatile long mRequestFrames = 0;
    private int mAnchorCodePoint = 0;
    private int mAnchorOffset = 0;
    // Synth thread + stop/error visibility: whether any audio reached the sink yet.
    // Ranges that arrive before the first audio chunk are stashed and flushed in
    // order then: the framework drops pre-audio ranges (the first word's
    // highlight never arrives on Android 17).
    private volatile boolean mAudioStarted = false;
    private java.util.ArrayList<int[]> mPendingRanges;
    private final AtomicBoolean mTrailingFlushed = new AtomicBoolean(false);
    private int mActiveWriters = 0;

    public TtsAudioDispatcher(AudioSink sink,
                              AudioOptimizer optimizer,
                              TextOffsetMap offsetMap,
                              String synthText,
                              int synthTextOffset,
                              int originalTextLength,
                              AtomicBoolean isStopped,
                              AtomicBoolean callbackDone,
                              Runnable onAbort) {
        mSink = sink;
        mOptimizer = optimizer;
        mOffsetMap = offsetMap;
        mSynthText = synthText;
        mSynthTextOffset = synthTextOffset;
        mOriginalTextLength = originalTextLength;
        mSynthTextCodePoints = synthText != null ? synthText.codePointCount(0, synthText.length()) : 0;
        mIsStopped = isStopped != null ? isStopped : new AtomicBoolean(false);
        mCallbackDone = callbackDone != null ? callbackDone : new AtomicBoolean(false);
        mOnAbort = onAbort;
    }

    public void setChunkContext(int chunkBase, long unitFrameBase) {
        mChunkBase = chunkBase;
        mUnitFrameBase = unitFrameBase;
        mPlaces = null;
    }

    /**
     * For a chunk said in other words than written (kana for kanji): the chunk's
     * code point behind each code point said, and one entry more for the end.
     * Null, and after every {@link #setChunkContext}: said as written.
     */
    public void setPlaces(int[] places) {
        mPlaces = places;
    }

    public long getRequestFrames() {
        return mRequestFrames;
    }

    public boolean isStopped() {
        return mIsStopped.get();
    }

    public boolean isDone() {
        return mCallbackDone.get();
    }

    /** Chunk size from the sink, asked once: it is a per-request constant. */
    private int mSafeChunkSize = -1;

    private int getSafeChunkSize() {
        if (mSafeChunkSize >= 0) {
            return mSafeChunkSize;
        }
        int max = mSink != null ? mSink.getMaxBufferSize() : 512;
        if (max <= 0) {
            max = 512;
        }
        if ((max & 1) != 0) {
            max--;
        }
        mSafeChunkSize = Math.max(2, max);
        return mSafeChunkSize;
    }

    private void flushTrailingFadeLocked() {
        if (!mAudioStarted || mSink == null || mOptimizer == null
                || !mTrailingFlushed.compareAndSet(false, true)) {
            return;
        }
        final byte[] tail;
        synchronized (mOptimizer) {
            tail = mOptimizer.generateTrailingFade();
        }
        if (tail != null && tail.length > 0) {
            try {
                int maxBytes = getSafeChunkSize();
                int offset = 0;
                while (offset < tail.length) {
                    int chunk = Math.min(maxBytes, tail.length - offset);
                    if (mSink.audioAvailable(tail, offset, chunk) != TextToSpeech.SUCCESS) {
                        break;
                    }
                    offset += chunk;
                }
            } catch (Throwable e) {
                Log.w(TAG, "Could not write the closing fade", e);
            }
        }
    }

    public void setStopped(boolean stopped) {
        boolean wasStopped = mIsStopped.getAndSet(stopped);
        if (stopped && !wasStopped) {
            synchronized (this) {
                if (mActiveWriters == 0 && mAudioStarted && !mCallbackDone.get()) {
                    flushTrailingFadeLocked();
                }
            }
        }
    }

    public void reportError(int errorCode) {
        synchronized (this) {
            mPendingRanges = null;
        }
        if (mSink != null && mCallbackDone.compareAndSet(false, true)) {
            // The framework dispatches error() only from done(), and its
            // rescue for a missing done() fires only after start(); an error
            // raised before start() without done() never reaches the client
            // (the utterance just hangs). Terminal pair, winner-only.
            mSink.error(errorCode);
            mSink.done();
        }
    }

    public void finish() {
        synchronized (this) {
            mPendingRanges = null;
            if (mSink != null && mCallbackDone.compareAndSet(false, true)) {
                flushTrailingFadeLocked();
                mSink.done();
            }
        }
    }

    public boolean writeAudio(byte[] audioData) {
        if (audioData == null || audioData.length == 0) {
            return !isStopped();
        }
        return writeAudio(audioData, 0, audioData.length);
    }

    public boolean writeAudio(byte[] audioData, int offset, int length) {
        return writeAudio(audioData, offset, length, true);
    }

    /**
     * @param enhance through the "Sound enhancement", made for eSpeak: natural voices
     *                have their own ({@link com.animeshahilya.espeakng.piper.VoiceTone})
     */
    private boolean writeAudio(byte[] audioData, int offset, int length, boolean enhance) {
        if (audioData == null || length <= 0) {
            return !isStopped() && !mCallbackDone.get();
        }
        if (mSink == null || mCallbackDone.get() || mIsStopped.get()) {
            return false;
        }
        // Clamp the slice to the array so a bad length from a synthesizer can
        // never throw here on the latency-critical synthesis thread.
        int safeOffset = Math.max(0, Math.min(offset, audioData.length));
        int safeEnd = Math.min(audioData.length, safeOffset + Math.max(0, length));
        if ((safeOffset & 1) != 0) {
            safeOffset++;
        }
        // Drop a trailing odd byte: 16-bit PCM never has one, and keeping it
        // would split a sample across audioAvailable() calls.
        if (((safeEnd - safeOffset) & 1) != 0) {
            safeEnd--;
        }
        if (safeEnd <= safeOffset) {
            return !isStopped() && !mCallbackDone.get();
        }

        synchronized (this) {
            if (mSink == null || mCallbackDone.get() || mIsStopped.get()) {
                return false;
            }
            mActiveWriters++;
        }
        boolean sinkRejected = false;
        try {
            if (mOptimizer != null) {
                synchronized (mOptimizer) {
                    if (enhance) {
                        mOptimizer.process(audioData, safeOffset, safeEnd - safeOffset);
                    } else {
                        mOptimizer.generateTrailingFade(); // eSpeak's last sample is no longer what a stop fades from
                    }
                }
            }

            int maxBytesToCopy = getSafeChunkSize();
            int currentOffset = safeOffset;
            int endOffset = safeEnd;

            while (currentOffset < endOffset) {
                if (mIsStopped.get() || mCallbackDone.get()) {
                    flushTrailingFadeIfActive();
                    return false;
                }
                int bytesToWrite = Math.min(maxBytesToCopy, endOffset - currentOffset);
                // Never split a sample across audioAvailable() calls.
                if ((bytesToWrite & 1) != 0) {
                    bytesToWrite--;
                }
                if (bytesToWrite <= 0) {
                    break;
                }
                if (mSink.audioAvailable(audioData, currentOffset, bytesToWrite) != TextToSpeech.SUCCESS) {
                    sinkRejected = true;
                    mIsStopped.set(true);
                    if (mOnAbort != null) {
                        try {
                            mOnAbort.run();
                        } catch (Throwable e) {
                            Log.w(TAG, "Could not stop the engine after a refused write", e);
                        }
                    }
                    return false;
                }
                if (!mAudioStarted) {
                    final java.util.ArrayList<int[]> pending;
                    synchronized (this) {
                        mAudioStarted = true;
                        pending = mPendingRanges;
                        mPendingRanges = null;
                    }
                    emitPendingRanges(pending);
                }
                currentOffset += bytesToWrite;
                mRequestFrames += bytesToWrite / 2; // 16-bit mono
            }
            return true;
        } finally {
            if (!sinkRejected && mIsStopped.get()) {
                flushTrailingFadeIfActive();
            }
            synchronized (this) {
                mActiveWriters--;
            }
        }
    }

    private void flushTrailingFadeIfActive() {
        if (mAudioStarted && !mCallbackDone.get()) {
            flushTrailingFadeLocked();
        }
    }

    public void dispatchWordBoundary(int textPosition, int textLength, int markerInFrames) {
        final String synthText = mSynthText;
        final AudioSink sink = mSink;
        if (synthText == null || sink == null || mCallbackDone.get() || mIsStopped.get()) {
            return;
        }

        // textPosition is 1-based code point in current chunk, re-base with mChunkBase:
        int first = textPosition - 1;
        int last = first + Math.max(textLength, 0);
        final int[] places = mPlaces;
        if (places != null) {
            first = places[Math.max(0, Math.min(first, places.length - 1))];
            // A piece is known by its start only, so a word ends where the next piece starts.
            int next = Math.max(0, Math.min(last, places.length - 1));
            while (next < places.length - 1 && places[next] <= first) {
                next++;
            }
            last = places[next];
        }
        final int wordStart = Math.max(0, first + mChunkBase);
        int start = codePointToOffset(wordStart);
        int end = codePointToOffset(Math.max(wordStart, last + mChunkBase));
        final TextOffsetMap offsetMap = mOffsetMap;
        if (offsetMap != null) {
            start = offsetMap.toPrevious(start);
            end = offsetMap.toPrevious(end);
        }

        int finalStart = mSynthTextOffset + start;
        int finalEnd = mSynthTextOffset + end;
        if (mOriginalTextLength > 0) {
            finalStart = Math.max(0, Math.min(mOriginalTextLength, finalStart));
            finalEnd = Math.max(0, Math.min(mOriginalTextLength, finalEnd));
        }
        if (finalEnd <= finalStart) {
            return;
        }

        final long marker = mUnitFrameBase + (long) markerInFrames;
        final int clampedMarker = marker > Integer.MAX_VALUE ? Integer.MAX_VALUE
                : (marker < 0 ? 0 : (int) marker);
        if (!mAudioStarted) {
            synchronized (this) {
                if (!mAudioStarted) {
                    if (mPendingRanges == null) {
                        mPendingRanges = new java.util.ArrayList<>();
                    }
                    mPendingRanges.add(new int[] {clampedMarker, finalStart, finalEnd});
                    return;
                }
            }
        }
        sink.rangeStart(clampedMarker, finalStart, finalEnd);
    }

    /** Emits stashed pre-audio ranges in order, once audio is flowing. */
    private void emitPendingRanges(java.util.ArrayList<int[]> pending) {
        if (pending == null || pending.isEmpty() || mSink == null) {
            return;
        }
        for (int[] r : pending) {
            if (mCallbackDone.get() || mIsStopped.get()) {
                return;
            }
            mSink.rangeStart(r[0], r[1], r[2]);
        }
    }

    /**
     * Converts a 0-based code point index within synthText into UTF-16 offset.
     */
    public int codePointToOffset(int codePointIndex) {
        final String text = mSynthText;
        if (text == null || codePointIndex <= 0) {
            return 0;
        }
        if (codePointIndex >= mSynthTextCodePoints) {
            return text.length();
        }
        try {
            if (codePointIndex < mAnchorCodePoint || mAnchorOffset > text.length()) {
                mAnchorCodePoint = 0;
                mAnchorOffset = 0;
            }
            mAnchorOffset = text.offsetByCodePoints(
                    mAnchorOffset, codePointIndex - mAnchorCodePoint);
            mAnchorCodePoint = codePointIndex;
            return mAnchorOffset;
        } catch (Exception e) {
            mAnchorCodePoint = 0;
            mAnchorOffset = 0;
            return 0;
        }
    }

    /**
     * Adapts this dispatcher into a {@link PiperEngine.Output}.
     *
     * @param espeak eSpeak's sound comes through it, not a natural voice's
     */
    public PiperEngine.Output asPiperOutput(boolean espeak) {
        return new PiperEngine.Output() {
            @Override
            public void word(int position, int length, int frame) {
                dispatchWordBoundary(position, length, frame);
            }

            @Override
            public boolean audio(byte[] pcm) {
                if (pcm == null || pcm.length == 0) {
                    return !isStopped();
                }
                return writeAudio(pcm, 0, pcm.length, espeak);
            }

            @Override
            public boolean audio(byte[] pcm, int offset, int length) {
                if (pcm == null || length <= 0) {
                    return !isStopped();
                }
                return writeAudio(pcm, offset, length, espeak);
            }

            @Override
            public boolean stopped() {
                return isStopped();
            }
        };
    }
}


