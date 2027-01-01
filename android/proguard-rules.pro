# jni/jni/eSpeakService.c binds to com.animeshahilya.espeakng.SpeechSynthesis by exact
# class and member name: the 20 `native` methods via JNI's Java_com_animeshahilya_espeakng_
# SpeechSynthesis_* symbol naming, plus nativeSynthCallback(byte[])/nativeSynthWordCallback
# (int,int,int) via explicit GetMethodID() lookups in nativeClassInit() - those two are
# private Java methods invoked FROM native code, with no Java-side call site for R8 to see,
# so nothing marks them as used without this rule. Renaming, inlining, or stripping any
# member of this class breaks synthesis at runtime with no compile-time warning. See
# the root CLAUDE.md's "Release signing" section for why minification was off until this
# rule existed and was verified on a real device.
-keep class com.animeshahilya.espeakng.SpeechSynthesis {
    *;
}

# Release-variant instrumentation tests minify the test APK too; these are
# compile-time-only annotations on androidx.test classes, safe to ignore.
# (AGP-generated suggestion from minifyReleaseAndroidTestWithR8.)
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.MustBeClosed

# ONNX Runtime (Piper natural voices): its JNI library binds to the Java API
# classes by name and creates some of them from native code.
-keep class ai.onnxruntime.** { *; }

# PiperModel.SessionGroup.mapped is never read in Java: it exists only to keep
# the memory-mapped optimized model alive while ONNX Runtime reads the weights
# straight out of it (session.use_ort_model_bytes_for_initializers). R8
# removed it as a write-only field, so the buffer was garbage-collected and
# unmapped seconds after a voice loaded, and the next inference read freed
# memory: SIGSEGV in OrtSession.run, a crash loop on every release build.
# These fields moved from PiperModel into SessionGroup once already and the
# rule silently stopped matching: after moving them again, check the release
# dex still has them (`dexdump -h`; mapping.txt omits kept, unrenamed fields).
-keepclassmembers class com.animeshahilya.espeakng.piper.PiperModel$SessionGroup {
    java.nio.ByteBuffer mapped;
    java.nio.ByteBuffer mappedDecoder;
}
# Pocket's optimized-copy mappings, for the same reason.
-keepclassmembers class com.animeshahilya.espeakng.piper.Pocket {
    java.nio.ByteBuffer[] mapped;
}
# And those of the models that read the text for a voice (Japanese, Hebrew, Belarusian).
-keepclassmembers class com.animeshahilya.espeakng.piper.ReaderModel {
    java.nio.ByteBuffer mapped;
}

# Phonon's and Pocket's engine (tools/phonon/src) calls Frames.frame by name, with no Java call site R8
# can tie to it. Every implementation is a lambda: the rule names the interface, which holds for
# all of them, merged or not (renamed, every request aborted: Galaxy S25, 2026-10-24).
-keep interface com.animeshahilya.espeakng.piper.PiperModel$Frames { boolean frame(float[]); }
-keepclassmembers class * implements com.animeshahilya.espeakng.piper.PiperModel$Frames {
    boolean frame(float[]);
}

# Problem reports (util/ProblemReporter) name the class and method that failed; renamed, one bug
# would get a new name, and a new issue, in every release. Names only: unused code still goes and
# the rest is still optimized.
-keep,allowshrinking,allowoptimization class com.animeshahilya.espeakng.** {
    <methods>;
}
-keepnames class * extends java.lang.Throwable
-keepattributes SourceFile,LineNumberTable
