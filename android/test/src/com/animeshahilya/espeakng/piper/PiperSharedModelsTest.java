package com.animeshahilya.espeakng.piper;

import com.animeshahilya.espeakng.piper.PiperVoiceStore;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class PiperSharedModelsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void sharedFileNameIsLowercaseMd5() {
        assertEquals("ec79152c6d730876ac0ed468c1aa72e5.onnx",
                PiperVoiceStore.sharedFileName("EC79152C6D730876AC0ED468C1AA72E5"));
        assertEquals("unknown.onnx", PiperVoiceStore.sharedFileName(null));
    }

    @Test
    public void linkOrCopyPreservesBytes() throws Exception {
        final File from = new File(tmp.getRoot(), "a.onnx");
        Files.write(from.toPath(), "model-bytes".getBytes(StandardCharsets.UTF_8));
        final File to = new File(tmp.getRoot(), "sub/b.onnx");
        assertTrue(SharedModels.linkOrCopy(from, to));
        assertArrayEquals(Files.readAllBytes(from.toPath()), Files.readAllBytes(to.toPath()));
        // Linking onto an existing file replaces it.
        Files.write(to.toPath(), "stale".getBytes(StandardCharsets.UTF_8));
        assertTrue(SharedModels.linkOrCopy(from, to));
        assertArrayEquals(Files.readAllBytes(from.toPath()), Files.readAllBytes(to.toPath()));
    }

    @Test
    public void linkOrCopyFailsCleanlyForMissingSource() throws Exception {
        assertFalse(SharedModels.linkOrCopy(
                new File(tmp.getRoot(), "nope.onnx"),
                new File(tmp.getRoot(), "out.onnx")));
    }

    @Test
    public void sameFileComparesCanonicalPaths() throws Exception {
        final File a = new File(tmp.getRoot(), "a.onnx");
        Files.write(a.toPath(), new byte[]{1});
        assertTrue(SharedModels.sameFile(a, new File(tmp.getRoot(), "sub/../a.onnx")));
        assertFalse(SharedModels.sameFile(a, new File(tmp.getRoot(), "b.onnx")));
    }

    @Test
    public void sameFileDetectsHardLinksAcrossDirectories() throws Exception {
        final File dirA = new File(tmp.getRoot(), "dirA");
        final File dirB = new File(tmp.getRoot(), "dirB");
        assertTrue(dirA.mkdirs() && dirB.mkdirs());
        final File a = new File(dirA, "model.onnx");
        Files.write(a.toPath(), new byte[]{1, 2, 3});
        final File b = new File(dirB, "model.onnx");
        try {
            Files.createLink(b.toPath(), a.toPath());
            // Hard links have different canonical paths but sameFile resolves to the same underlying file
            assertTrue(SharedModels.sameFile(a, b));
            assertTrue(SharedModels.sameFile(b, a));
        } catch (UnsupportedOperationException | java.io.IOException ignored) {
            // OS or filesystem doesn't support hard links in tmp
        }
        final File different = new File(dirB, "other.onnx");
        Files.write(different.toPath(), new byte[]{1, 2, 3});
        assertFalse(SharedModels.sameFile(a, different));
    }

    @Test
    public void collectSharedGarbageCleansUnreferencedAndTmpFiles() throws Exception {
        final File sharedDir = tmp.newFolder("shared");
        final String md5Keep = "0123456789abcdef0123456789abcdef";
        final String md5Drop = "fedcba9876543210fedcba9876543210";

        final File keepOnnx = new File(sharedDir, md5Keep + ".onnx");
        final File keepEnc = new File(sharedDir, md5Keep + ".1.20.0.enc.ort");
        final File keepDec = new File(sharedDir, md5Keep + ".1.20.0.dec.ort");

        final File dropOnnx = new File(sharedDir, md5Drop + ".onnx");
        final File dropEnc = new File(sharedDir, md5Drop + ".1.20.0.enc.ort");
        final File tmpFile = new File(sharedDir, "model.onnx.tmp");

        Files.write(keepOnnx.toPath(), new byte[]{1});
        Files.write(keepEnc.toPath(), new byte[]{2});
        Files.write(keepDec.toPath(), new byte[]{3});
        Files.write(dropOnnx.toPath(), new byte[]{4});
        Files.write(dropEnc.toPath(), new byte[]{5});
        Files.write(tmpFile.toPath(), new byte[]{6});
        assertTrue(tmpFile.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L));
        final File beingWritten = new File(sharedDir, "other.onnx.tmp");
        Files.write(beingWritten.toPath(), new byte[]{6});

        SharedModels.collectSharedGarbage(sharedDir, java.util.Collections.singleton(md5Keep), null);

        assertTrue(keepOnnx.isFile());
        assertTrue(keepEnc.isFile());
        assertTrue(keepDec.isFile());
        assertFalse(dropOnnx.exists());
        assertFalse(dropEnc.exists());
        assertFalse(tmpFile.exists());
        assertTrue(beingWritten.exists());

        // Other runtimes' copies go once this runtime's exists (newer ones too:
        // a test build may have run); a copy with no current twin stays.
        final File older = new File(sharedDir, md5Keep + ".1.19.0.enc.ort");
        final File newer = new File(sharedDir, md5Keep + ".1.21.0.enc.ort");
        final File lone = new File(sharedDir, md5Keep + ".1.19.0.st-flow96.ctx.onnx");
        Files.write(older.toPath(), new byte[]{7});
        Files.write(newer.toPath(), new byte[]{8});
        Files.write(lone.toPath(), new byte[]{9});
        SharedModels.collectSharedGarbage(sharedDir, java.util.Collections.singleton(md5Keep), "1.20.0");
        assertFalse(older.exists());
        assertFalse(newer.exists());
        assertTrue(keepEnc.isFile());
        assertTrue(keepDec.isFile());
        assertTrue(lone.isFile());
        assertTrue(keepOnnx.isFile());
    }

    /** A damaged shared copy goes at its second failure; at the first only the voice's link does. */
    @Test
    public void unloadableSharedCopyIsNotLinkedForever() throws Exception {
        final File shared = new File(tmp.newFolder(PiperVoiceStore.SHARED_DIR), "0123.1.30.0.enc.ort");
        Files.write(shared.toPath(), new byte[]{1});
        final File link = new File(tmp.newFolder("voice"), "model.1.30.0.enc.ort");
        for (int failure = 1; failure <= 2; failure++) {
            assertTrue(SharedModels.linkOrCopy(shared, link));
            org.junit.Assume.assumeTrue("no links here", Files.isSymbolicLink(link.toPath()));
            ModelFiles.dropUnloadable(link);
            assertFalse(link.exists());
            assertEquals(failure == 1, shared.isFile());
        }
        // A voice's own copy goes at once
        Files.write(link.toPath(), new byte[]{1});
        ModelFiles.dropUnloadable(link);
        assertFalse(link.exists());
    }

    @Test
    public void collectVoiceGarbageDropsOtherRuntimesCopiesWithACurrentTwin() throws Exception {
        final File voice = tmp.newFolder("voice");
        final String[] names = {
                "model.1.30.0.enc.ort", "model.1.29.0.enc.ort", // superseded
                "model.1.30.0.npuenc.6739950.ctx.onnx", "model.1.29.0.npuenc.6739950.ctx.onnx", // superseded
                "model.1.29.0.dec.ort", // no current twin: adopted when the original is gone
                "model.onnx.json", "npuenc.onnx"};
        for (String n : names) {
            Files.write(new File(voice, n).toPath(), new byte[]{1});
        }
        SharedModels.collectVoiceGarbage(voice, "1.30.0");
        assertFalse(new File(voice, "model.1.29.0.enc.ort").exists());
        assertFalse(new File(voice, "model.1.29.0.npuenc.6739950.ctx.onnx").exists());
        assertTrue(new File(voice, "model.1.29.0.dec.ort").isFile());
        assertTrue(new File(voice, "model.1.30.0.enc.ort").isFile());
        assertTrue(new File(voice, "model.1.30.0.npuenc.6739950.ctx.onnx").isFile());
        assertTrue(new File(voice, "model.onnx.json").isFile());
        assertTrue(new File(voice, "npuenc.onnx").isFile());
        // Runtime not loaded yet: nothing is judged superseded.
        Files.write(new File(voice, "model.1.29.0.enc.ort").toPath(), new byte[]{1});
        SharedModels.collectVoiceGarbage(voice, null);
        assertTrue(new File(voice, "model.1.29.0.enc.ort").isFile());
    }
}
