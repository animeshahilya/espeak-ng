/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.tts;

import com.animeshahilya.espeakng.tts.VoiceEngine;
import com.animeshahilya.espeakng.tts.VoiceEngineRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class VoiceEngineRegistryTest {

    private static class TestEngine implements VoiceEngine {
        final String id;
        final AtomicBoolean stopped = new AtomicBoolean(false);
        final AtomicInteger trimmedLevel = new AtomicInteger(-1);

        TestEngine(String id) {
            this.id = id;
        }

        @Override
        public String getId() {
            return id;
        }

        @Override
        public void onStop() {
            stopped.set(true);
        }

        @Override
        public void onTrimMemory(int level) {
            trimmedLevel.set(level);
        }
    }

    private final VoiceEngineRegistry registry = VoiceEngineRegistry.getInstance();

    @Before
    @After
    public void cleanup() {
        registry.clear();
    }

    @Test
    public void registersAndRetrievesEngines() {
        TestEngine engine1 = new TestEngine("engine1");
        TestEngine engine2 = new TestEngine("engine2");

        registry.register(engine1);
        registry.register(engine2);

        assertSame(engine1, registry.getEngine("engine1"));
        assertSame(engine2, registry.getEngine("engine2"));

        assertNull(registry.getEngine("unknown"));
        assertTrue(registry.unregister(engine1));
        assertNull(registry.getEngine("engine1"));
        assertSame(engine2, registry.getEngine("engine2"));
    }

    @Test
    public void unregisteringAnOldInstanceKeepsTheNewOne() {
        TestEngine old = new TestEngine("e");
        TestEngine current = new TestEngine("e");
        registry.register(old);
        registry.register(current); // a new service instance, same id

        assertFalse(registry.unregister(old));
        assertSame(current, registry.getEngine("e"));
        assertTrue(registry.unregister(current));
        assertNull(registry.getEngine("e"));
    }

    @Test
    public void broadcastsStopAndTrimToAllRegisteredEngines() {
        TestEngine engine1 = new TestEngine("e1");
        TestEngine engine2 = new TestEngine("e2");

        registry.register(engine1);
        registry.register(engine2);

        registry.stopAll();
        assertTrue(engine1.stopped.get());
        assertTrue(engine2.stopped.get());

        registry.trimAll(80);
        assertEquals(80, engine1.trimmedLevel.get());
        assertEquals(80, engine2.trimmedLevel.get());
    }
}
