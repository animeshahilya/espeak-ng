/*
 * Copyright (C) 2022 Beka Gozalishvili
 * Copyright (C) 2013 Reece H. Dunn
 * Copyright (C) 2011 The Android Open Source Project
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

package com.animeshahilya.espeakng.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.TtsSettingsActivity;
import com.animeshahilya.espeakng.piper.PiperSettings;
import com.animeshahilya.espeakng.piper.PiperVoiceStore;
import com.animeshahilya.espeakng.piper.VoiceImport;
import com.animeshahilya.espeakng.piper.VoiceKind;
import com.animeshahilya.espeakng.text.AsciiUtils;
import com.animeshahilya.espeakng.tts.CheckVoiceData;
import com.animeshahilya.espeakng.tts.ImportedVariants;
import com.animeshahilya.espeakng.tts.DownloadVoiceData;
import com.animeshahilya.espeakng.util.FileUtils;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Files the user picks for the settings screen (dictionaries, backups, voice profiles, voice data): read or written off the main thread, with the result reported on it.
 */
public final class PickedFiles {
    private static final String TAG = "PickedFiles";

    private PickedFiles() {
    }

    /** Unit of background work for {@link #runInBackground}. */
    public interface BackgroundWork<T> {
        T run();
    }

    /** Main-thread continuation for {@link #runInBackground}. */
    public interface BackgroundDone<T> {
        void done(T result);
    }

    /** Runs {@code work} on a worker thread, then {@code done} on the main thread. */
    private static <T> void runInBackground(final BackgroundWork<T> work, final BackgroundDone<T> done) {
        EspeakApp.runAsync(() -> {
            final T result = work.run();
            new Handler(Looper.getMainLooper()).post(() -> done.done(result));
        });
    }

    public interface ReadPicked<T> {
        T from(InputStream in) throws Exception;
    }

    public interface WritePicked {
        void to(OutputStream out) throws Exception;
    }

    /**
     * Reads the file the user picked off the main thread; {@code done} gets
     * {@code failed} when it cannot be read, and is skipped once the screen is gone.
     */
    public static <T> void readPicked(Activity activity, Uri uri, String what, T failed, ReadPicked<T> read,
                                       BackgroundDone<T> done) {
        runInBackground(() -> {
            try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                return in != null ? read.from(in) : failed;
            } catch (Exception e) {
                Log.e(TAG, what + " import failed", e);
                return failed;
            }
        }, result -> {
            if (!TtsSettingsActivity.isGone(activity)) {
                done.done(result);
            }
        });
    }

    /** Writes the file the user picked off the main thread, then says whether it worked. */
    public static void writePicked(Activity activity, Uri uri, String what, WritePicked write,
                                    int doneRes, int failedRes) {
        writePicked(activity, uri, what, write, doneRes, failedRes, null);
    }

    /** Plain "w" leaves the end of a longer old file behind; a few providers know no other mode. */
    private static OutputStream openToWrite(Activity activity, Uri uri) throws IOException {
        try {
            return activity.getContentResolver().openOutputStream(uri, "wt");
        } catch (IOException | RuntimeException e) {
            return activity.getContentResolver().openOutputStream(uri);
        }
    }

    /** As above, with {@code after} run on the main thread after the outcome toast. */
    public static void writePicked(Activity activity, Uri uri, String what, WritePicked write,
                                    int doneRes, int failedRes, Runnable after) {
        runInBackground(() -> {
            try (OutputStream out = openToWrite(activity, uri)) {
                if (out == null) {
                    return false;
                }
                write.to(out);
                return true;
            } catch (Exception e) {
                Log.e(TAG, what + " export failed", e);
                return false;
            }
        }, ok -> {
            if (!TtsSettingsActivity.isGone(activity)) {
                Toast.makeText(activity, ok ? doneRes : failedRes, Toast.LENGTH_SHORT).show();
                if (after != null) {
                    after.run();
                }
            }
        });
    }

    /** The name the providing app gives the file. */
    static String displayName(Context context, Uri uri) {
        return getFileNameFromUri(context, uri);
    }

    private static String getFileNameFromUri(Context context, Uri uri) {
        String result = null;
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = context.getContentResolver().query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (nameIndex != -1) {
                        result = cursor.getString(nameIndex);
                    }
                }
            } catch (Exception e) {
                // Ignore fallback
            }
        }
        if (result == null) {
            result = uri.getLastPathSegment();
            if (result != null) {
                int cut = result.lastIndexOf('/');
                if (cut != -1) {
                    result = result.substring(cut + 1);
                }
            }
        }
        return result != null ? result : "imported_data";
    }

    /** Installs the natural voices the user picked (archives, or their files); says how it went. */
    public static void importNaturalVoice(final Activity activity, final java.util.List<Uri> uris) {
        Toast.makeText(activity, R.string.piper_import_started, Toast.LENGTH_LONG).show();
        // A dialog, not a Toast: the outcome (often a specific refusal) must
        // be re-readable by ear, like the share-entry path's result dialog.
        importNaturalVoice(activity, uris, null,
                (message, voices) -> {
                    final MaterialAlertDialogBuilder dialog = new MaterialAlertDialogBuilder(activity)
                            .setTitle(R.string.piper_import_result_title)
                            .setMessage(message)
                            .setPositiveButton(android.R.string.ok, null);
                    if (!voices.isEmpty()) { // to hear it, or choose it for its language
                        dialog.setNeutralButton(voices.size() == 1 ? R.string.piper_import_open_voice
                                : R.string.piper_manage_title, (d, w) -> PiperSettings.openImported(activity, voices));
                    }
                    SettingsDialogs.show(dialog.create());
                }, null);
    }

    /** How a natural-voice import ended: the message for the user, and the keys of the voices installed. */
    public interface ImportResult {
        void done(String message, java.util.List<String> voices);
    }

    /**
     * Installs the natural voice in {@code uris} and hands {@code result}
     * what to tell the user, on the main thread, unless the activity is gone.
     * Where the voice's files do not tell its language the user picks it
     * (VoxSherpa asks for every import; here only when it is needed);
     * {@code cancelled} runs if they don't.
     */
    public static void importNaturalVoice(final Activity activity, final java.util.List<Uri> uris,
                                          final String language, final ImportResult result,
                                          final Runnable cancelled) {
        final Context storage = EspeakApp.requireStorageContext(activity);
        final Context app = activity.getApplicationContext();
        final java.util.List<String> names = new java.util.ArrayList<>();
        for (Uri uri : uris) {
            names.add(getFileNameFromUri(activity, uri));
        }
        final java.util.List<String> imported = new java.util.ArrayList<>();
        final java.util.List<String> choices = new java.util.ArrayList<>();
        runInBackground(() -> {
            try {
                final VoiceImport.Result r = VoiceImport.install(app, storage, uris, names, language);
                for (PiperVoiceStore.Installed v : r.voices) {
                    imported.add(v.key);
                }
                String done = importedText(activity, r);
                if (imported.isEmpty()) {
                    return done;
                }
                // Imported while natural voices are off, it would stay silent with no hint why.
                return PiperVoiceStore.isEnabled(EspeakApp.prefs(storage)) ? done
                        : done + " " + activity.getString(R.string.piper_import_turn_on);
            } catch (VoiceImport.ImportException e) {
                Log.w(TAG, "Voice import refused: " + e.getMessage());
                if (e.languages != null) {
                    choices.addAll(e.languages);
                }
                return e.messageRes == R.string.piper_import_language && language == null
                        ? null : e.message(activity);
            }
        }, message -> {
            if (TtsSettingsActivity.isGone(activity)) {
                return;
            }
            if (message == null) {
                askLanguage(activity, choices, chosen -> importNaturalVoice(activity, uris, chosen, result, cancelled),
                        cancelled);
            } else {
                result.done(message, imported);
            }
        });
    }

    /** What was imported, one voice in a sentence and several as a list, and what was not. */
    private static String importedText(Context context, VoiceImport.Result r) {
        final StringBuilder out = new StringBuilder();
        boolean tinyVoca = false;
        if (r.voices.size() > 1) {
            out.append(context.getString(R.string.piper_import_done_several, r.voices.size()));
        }
        for (PiperVoiceStore.Installed v : r.voices) {
            tinyVoca |= v.config.kind == VoiceKind.TINY_VOCA || v.config.kind == VoiceKind.TINY_INDIC;
            final String language = PiperSettings.languageName(v.config.languageFamily);
            if (r.voices.size() > 1) {
                out.append('\n').append(v.config.displayName()).append(", ").append(language);
                if (v.config.kind.maker() != null) {
                    out.append(", ").append(v.config.kind.maker());
                }
            } else {
                out.append(context.getString(R.string.piper_import_done, v.config.displayName(), language)).append('.');
                if (v.config.kind.maker() != null) {
                    out.append(' ').append(context.getString(R.string.piper_import_kind, v.config.kind.maker()));
                }
                if (v.config.numSpeakers > 1) {
                    out.append(' ').append(context.getString(R.string.piper_import_speakers_note, v.config.numSpeakers));
                }
            }
        }
        if (!r.failed.isEmpty()) {
            out.append(out.length() > 0 ? "\n\n" : "").append(context.getString(R.string.piper_import_not_done));
            for (String[] f : r.failed) {
                // Several reasons name the file themselves: not twice.
                out.append('\n').append(f[1].contains(f[0]) ? f[1] : f[0] + ": " + f[1]);
            }
        }
        if (tinyVoca) {
            out.append(r.voices.size() > 1 || !r.failed.isEmpty() ? "\n\n" : " ")
                    .append(context.getString(R.string.piper_import_tiny_voca_note));
        }
        return out.toString();
    }

    /**
     * The languages a voice may speak ({@code only} these, if any), by name; {@code then} gets the
     * chosen ISO code, {@code cancelled} (if any) runs when none is chosen.
     */
    private static void askLanguage(Activity activity, java.util.List<String> only, java.util.function.Consumer<String> then,
                                    Runnable cancelled) {
        final java.util.Locale ui = java.util.Locale.getDefault();
        final java.util.List<String[]> languages = new java.util.ArrayList<>();
        // Android's own list also has hundreds of three-letter ones (Akkadian, Afrihili...).
        final java.util.Set<String> codes = new java.util.LinkedHashSet<>(
                java.util.Arrays.asList(java.util.Locale.getISOLanguages()));
        codes.removeIf(code -> code.length() != 2);
        codes.addAll(VoiceImport.THREE_LETTER_LANGUAGES);
        if (!only.isEmpty()) {
            codes.clear();
            codes.addAll(only);
        }
        for (String code : codes) {
            final String name = java.util.Locale.forLanguageTag(code).getDisplayLanguage(ui);
            if (!name.isEmpty() && !name.equalsIgnoreCase(code)) {
                languages.add(new String[] {code, name});
            }
        }
        final java.text.Collator collator = java.text.Collator.getInstance(ui);
        languages.sort((a, b) -> collator.compare(a[1], b[1]));
        final String[] labels = new String[languages.size()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = languages.get(i)[1];
        }
        final androidx.appcompat.app.AlertDialog dialog =
                new com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.piper_import_language)
                        .setItems(labels, (d, which) -> then.accept(languages.get(which)[0]))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setOnCancelListener(d -> {
                            if (cancelled != null) {
                                cancelled.run();
                            }
                        })
                        .create();
        SettingsDialogs.show(dialog);
        if (cancelled != null) {
            // The Cancel button dismisses without cancelling; a choice dismisses too.
            dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).setOnClickListener(v -> {
                dialog.dismiss();
                cancelled.run();
            });
        }
    }

    /** Up to {@code max} bytes from the stream (fewer only at its end). */
    private static byte[] readUpTo(InputStream in, int max) throws java.io.IOException {
        final byte[] buf = new byte[max];
        int n = 0;
        int r;
        while (n < max && (r = in.read(buf, n, max - n)) > 0) {
            n += r;
        }
        return java.util.Arrays.copyOf(buf, n);
    }

    /** Voice data is ~30 MB in all; an import far past that is not voice data. */
    private static final long MAX_VOICE_IMPORT_BYTES = 200L * 1024 * 1024;

    /**
     * eSpeak voice files, or a natural voice's: a natural voice's archive
     * used to be unpacked into eSpeak's data and reported as imported,
     * while no voice appeared.
     */
    public static void importVoiceFiles(final Activity activity, final java.util.List<Uri> uris) {
        runInBackground(() -> {
            for (Uri uri : uris) {
                try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                    if (in != null && VoiceImport.isNaturalVoiceFile(getFileNameFromUri(activity, uri), in)) {
                        return true;
                    }
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "Cannot look into the picked file", e); // its import says so
                }
            }
            return false;
        }, natural -> {
            if (TtsSettingsActivity.isGone(activity)) {
                return;
            }
            if (natural) {
                importNaturalVoice(activity, uris);
                return;
            }
            for (Uri uri : uris) {
                importVoiceUri(activity, uri);
            }
        });
    }

    private static void importVoiceUri(final Activity activity, final Uri uri) {
        final Context storage = EspeakApp.requireStorageContext(activity);
        final String[] variant = new String[1]; // set when the file was a voice variant
        runInBackground(new BackgroundWork<Boolean>() {
            @Override public Boolean run() {
                boolean success = false;
                String fileName = getFileNameFromUri(activity, uri);
                File targetDir = CheckVoiceData.getDataPath(storage);
                if (!targetDir.exists()) {
                    targetDir.mkdirs();
                }

                // The extraction lock: the engine reads this tree, and a
                // data refresh may be rewriting it at the same moment.
                synchronized (CheckVoiceData.EXTRACT_LOCK) {
                try (InputStream inputStream = activity.getContentResolver().openInputStream(uri)) {
                    if (inputStream != null) {
                        if (AsciiUtils.endsWithIgnoreCase(fileName, ".zip")) {
                            FileUtils.extractZip(inputStream, targetDir, MAX_VOICE_IMPORT_BYTES);
                            success = true;
                        } else {
                            File outFile = new File(targetDir, fileName);
                            // Same containment guarantee FileUtils.extractZip
                            // enforces per entry: a crafted display name (or
                            // one reported by a content provider) must not be
                            // able to write outside the voice data directory.
                            if (outFile.getCanonicalPath()
                                    .startsWith(targetDir.getCanonicalPath() + File.separator)) {
                                // A small text file may be a voice variant (NVDA users
                                // share them); it goes where eSpeak finds variants.
                                final byte[] head = readUpTo(inputStream, ImportedVariants.MAX_BYTES + 1);
                                if (head.length <= ImportedVariants.MAX_BYTES) {
                                    variant[0] = ImportedVariants.add(storage, fileName, head);
                                }
                                if (variant[0] != null) {
                                    success = true;
                                } else {
                                    try (OutputStream fos = new FileOutputStream(outFile)) {
                                        fos.write(head);
                                        byte[] buffer = new byte[8192];
                                        int len;
                                        while ((len = inputStream.read(buffer)) > 0) {
                                            fos.write(buffer, 0, len);
                                        }
                                        success = true;
                                    }
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Error importing voice data from URI", e);
                    success = false;
                }
                }
                return success;
            }
        }, new BackgroundDone<Boolean>() {
            @Override public void done(Boolean finalSuccess) {
                if (TtsSettingsActivity.isGone(activity)) return;
                if (finalSuccess) {
                    LanguageLabels.forgetLangInfo();
                    final Intent updated =
                            new Intent(DownloadVoiceData.BROADCAST_LANGUAGES_UPDATED);
                    // Same scoping as DownloadVoiceData: only this
                    // app's TtsService should act on it.
                    updated.setPackage(activity.getPackageName());
                    activity.sendBroadcast(updated);
                    Toast.makeText(activity, variant[0] != null
                            ? activity.getString(R.string.import_variant_success, variant[0])
                            : activity.getString(R.string.import_voice_success), Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(activity, R.string.import_voice_error, Toast.LENGTH_SHORT).show();
                }
            }
        });
    }
}
