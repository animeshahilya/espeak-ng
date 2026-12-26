package com.animeshahilya.espeakng;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.tts.CheckVoiceData;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android asks for the languages (CheckVoiceData) while the app is still listing the voices, as after an update:
 * each held the lock the other waited for, and the app froze (Galaxy S25 Ultra, 2.20).
 */
@RunWith(AndroidJUnit4.class)
public class StartupLocksDeviceTest {
    @Test
    public void askingForLanguagesWhileVoicesAreListedDoesNotFreeze() throws Exception {
        final Instrumentation in = InstrumentationRegistry.getInstrumentation();
        final Context storage = EspeakApp.requireStorageContext(in.getTargetContext());
        final AtomicBoolean stop = new AtomicBoolean();
        final CountDownLatch ended = new CountDownLatch(1);
        final Thread lister = new Thread(() -> {
            final SpeechSynthesis engine = new SpeechSynthesis(storage, null);
            while (!stop.get()) {
                SpeechSynthesis.clearVoiceCache();
                SystemClock.sleep(2); // else this loop keeps the lock from the main thread for seconds
                engine.getAvailableVoices();
            }
            ended.countDown();
        });
        lister.setDaemon(true);
        lister.start();
        for (int i = 0; i < 60; i++) {
            final CountDownLatch created = new CountDownLatch(1);
            in.getTargetContext().startActivity(new Intent(in.getTargetContext(), CheckVoiceData.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            in.waitForIdle(created::countDown);
            if (!created.await(10, TimeUnit.SECONDS)) {
                fail("frozen at request " + i + "\nmain " + Arrays.toString(Looper.getMainLooper().getThread().getStackTrace())
                        + "\nlister " + Arrays.toString(lister.getStackTrace()));
            }
            Thread.sleep(20);
        }
        stop.set(true);
        assertTrue("the voice listing is frozen", ended.await(10, TimeUnit.SECONDS));
        assertFalse(SpeechSynthesis.cachedVoices().isEmpty());
    }
}
