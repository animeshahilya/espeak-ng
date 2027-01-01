# eSpeak NG Advanced

[![Android CI](https://github.com/animeshahilya/espeak-ng/actions/workflows/android.yml/badge.svg)](https://github.com/animeshahilya/espeak-ng/actions/workflows/android.yml)
[![Code Quality](https://github.com/animeshahilya/espeak-ng/actions/workflows/quality.yml/badge.svg)](https://github.com/animeshahilya/espeak-ng/actions/workflows/quality.yml)
[![Release](https://github.com/animeshahilya/espeak-ng/actions/workflows/release.yml/badge.svg)](https://github.com/animeshahilya/espeak-ng/actions/workflows/release.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](COPYING)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-green.svg)](android/)
[![150+ languages](https://img.shields.io/badge/Languages-150%2B-brightgreen.svg)](espeak-ng-data/lang)
[![Contributor Covenant](https://img.shields.io/badge/Contributor%20Covenant-2.1-4baaaa.svg)](CODE_OF_CONDUCT.md)

eSpeak NG Advanced is eSpeak NG as an Android text-to-speech engine, made for screen reader users: TalkBack, Jieshuo, Commentary and others.

It speaks the way eSpeak NG speaks in NVDA, so it sounds familiar if you already use NVDA. The Indian languages are the one exception: they get extra fixes here, and those fixes change Indian voices only. Everything else beyond NVDA is a setting you turn on yourself.

- **Offline.** More than 150 languages are built in. Speech never uses the internet: only natural voice downloads and update checks do.
- **Natural voices, if you want them.** Download human-sounding voices and choose, language by language, whether eSpeak or a natural voice reads each one. They use this app's own pronunciation, including its Indian-language fixes and your dictionary.
- **Talks before you unlock.** After a restart, your screen reader speaks on the lock screen.
- **Fast.** Starts speaking at once and stays clear at very high speech rates.
- **Built for TalkBack.** Headings and clear labels throughout, speed, pitch and volume you change by swiping up or down, and character-by-character reading that handles emoji and other special characters.
- **Phones and watches.** Android 8.0 and newer, including Wear OS.
- **Also for NVDA.** The same engine and natural voices are an add-on for NVDA on Windows.

---

## Download

- **Latest release:** [GitHub Releases](https://github.com/animeshahilya/espeak-ng/releases/latest). Download `espeak-ng-<version>.apk` and open it to install.
- **32-bit phones (beta):** if the normal app will not install on an older phone, try [the 32-bit beta](https://github.com/animeshahilya/espeak-ng/releases/tag/v2.20-32bit-beta1). It has everything except natural voices.
- **Updates:** the app checks for a new version when you open its settings, at most once a day, or when you press **Check for updates** in **Backup and about**. **Update** opens the download in your browser, and Android installs it over the old version with your settings and voices kept.
- **NVDA on Windows:** the same engine is also an [NVDA add-on](nvda-addon/readme.md). In NVDA, open **Tools**, then **Add-on store**, and search for **eSpeak NG Advanced**. The newest version is also attached to each release as a file ending in `.nvda-addon`.
- **Test builds:** every change builds an APK, attached to its [CI run](https://github.com/animeshahilya/espeak-ng/actions/workflows/android.yml).

---

## Contents

- [NVDA parity](#nvda-parity)
- [Settings](#settings)
- [Natural voices](#natural-voices)
- [User dictionary](#user-dictionary)
- [Indian languages](#indian-languages)
- [Building](#building)
- [Testing](#testing)
- [Contributing](#contributing)
- [Security and privacy](#security-and-privacy)
- [License](#license)
- [Acknowledgments](#acknowledgments)

---

## NVDA parity

Every voice except the Indian ones sounds the same as eSpeak NG in NVDA. The app follows NVDA in three areas:

- **Symbols and punctuation** are read with NVDA's symbol rules and its None, Some, Most and All levels, in each voice's own language.
- **Emoji** are read by their CLDR names in the voice's own language, as NVDA reads them.
- **Numbers, dates, times and currency** are left to eSpeak itself, as in NVDA. Indian number reading (lakh, crore, ₹) is added only when an Indian voice is speaking.

Everything the app adds on top, such as money, maths or code reading, is off by default, so out of the box it sounds just like NVDA.

---

## Settings

Settings are grouped the way they appear in the app. At first you see only the settings NVDA has; **Show advanced options** shows the rest. The search button in the top bar finds any setting, hidden ones too, and jumps straight to it. The settings are fully in English, Arabic, Brazilian Portuguese, French, German, Hindi, Russian, Spanish and Turkish, and partly in many more. On Android 13 and newer you can pick the language for this app alone in Android's settings.

### Voice

- **Voice variant:** male 1–8, female 1–6, Klatt 1–6, about 250 character voices (such as Max and Edward), and young, old, croak and whisper. Variant files shared by NVDA users can be imported too.
- **Speech rate**, with an optional **rate boost** (2× to 5×) for very fast listening.
- **Pitch**, **volume** (up to 200%) and **pitch variation.**
- **Hear the voice:** hear your current settings.
- **Natural voices:** see [Natural voices](#natural-voices).
- **Sound:** **Smoother sound** (a softer, less buzzy eSpeak) and **Sound enhancement** (warmth, clarity, even loudness and more, each part on its own, with a preview).
- **Voice list:** which languages show in Android's voice list, and favorite voices shown first.
- **Presets:** **Reset to NVDA defaults**, and named voice setups you switch from here, from a Quick Settings tile or from Tasker. Save and load them as files to share.

### Reading

- **Speak punctuation:** None, Some, Most, All, or your own set of characters.
- **Text and symbols**
  - **Symbols and emoji:** short tones for brackets and quotes, a symbol in quotes named by its meaning ("Press '_' to" as "press 'line' to"), repeated symbols and emoji counted ("20 dash"), and emoji named or skipped.
  - **Capital letters:** say nothing, play a sound, raise the pitch, or say "capital", always or only when reading by character.
  - **Cleanup:** Markdown cleanup, shorter web addresses, expanded abbreviations (English), clearer app names and acronyms (ChatGPT, UPI, OTP), split joined words (getUserName as "get User Name"), and fancy fonts (𝐇𝐞𝐥𝐥𝐨) read as plain text.
- **Pronunciation**
  - **Dictionaries:** the **User dictionary** (see [User dictionary](#user-dictionary)) and **Better pronunciation** (newer word fixes from eSpeak NG contributors for Amharic, Arabic, Belarusian, Dutch, English, Finnish, French, German, Greek, Haitian Creole, Hebrew, Kazakh, Lithuanian, Oromo, Pashto, Persian, Polish, Russian, Spanish, Swedish and Turkish).
  - **Read Japanese kanji:** lets eSpeak's Japanese voice read kanji, with a dictionary (14 MB) that downloads once. Off by default.
  - **Reading style:** reading mode (normal, spelling or code), intonation (natural, flat or expressive, each with optional clearer questions) and phonetic letters (Alfa, Bravo).
  - **Pauses:** how long pauses last, a gap between words, and short pauses in long sentences without commas (English and Hindi), with a preview.
  - **Indian languages:** lakh, crore and rupees (₹1,00,000, 5L, 2cr), named Devanagari vowel signs, and **Read Hinglish (beta)**: Hindi typed in English letters ("aap kaise ho") read with Hindi pronunciation.
- **Numbers**
  - **Format:** digit grouping: long numbers read whole, digit by digit, or in pairs or threes, with or without pauses, from a length you choose.
  - **Everyday:** money ($5.50 as "5 dollars 50 cents"), phone numbers, codes digit by digit (OTPs, PINs) and dates.
  - **Maths and notation:** maths, fractions, superscripts and subscripts, dimensions, temperatures, Roman numerals and ordinals.
  - Everything here is off by default except Indian numbering for Indian voices, and the page has a live preview.
- **Mixed languages:** words in another language or script.
  - **Language for each script:** read Devanagari as Marathi, Nepali or Konkani instead of Hindi, Bengali script as Assamese, Arabic script as Urdu, Persian, Pashto, Sindhi or Kurdish, and English words in other text with an Indian or American accent. Cyrillic, Hebrew, Telugu, Odia, Chinese, Japanese and Ethiopic text, which eSpeak otherwise spells letter by letter, can be read as words in a language you pick. Every script starts on eSpeak's own choice, so nothing changes until you pick one.
  - **Language detection:** tells apart languages that share a script, such as Arabic, Kurdish, Persian and Urdu, or Russian, Ukrainian and Tajik. Also here: how readily speech switches language, recognising Spanish, French, German, Italian and Portuguese phrases, and following the keyboard's language for typed letters.
  - **Numbers and times** and **Language of emoji names:** which language reads them.
  - **Speech by language:** a speed, pitch and volume for each language, a pause or tone where the language changes, and which voice reads it inside other text.
  - **Try your own text:** speaks your text and shows which language and voice read each part.

### More

- **Apps and speech control:** a speed, pitch and punctuation for each app, or stop apps from changing your rate, pitch and volume; **Recent speech** (hear what was just said again, slowly or spelled, or copy it; nothing is kept unless you add its Quick Settings tile, and only for 5 minutes); **Let other apps change settings** (Tasker and similar apps); and a **Sleep timer** that stops reading apps after a set time while the screen reader keeps talking.
- **Backup and about**
  - **Backup and restore** of all settings and your dictionary in one file, **Import eSpeak voice or dictionary**, and **Export activity log** for troubleshooting.
  - **About** and **Check for updates.**

On a watch, phone-only settings are hidden.

---

## Natural voices

eSpeak is built for speed: it starts instantly and stays clear at very high rates, which is what most screen reader users want. Some people would rather hear a human-sounding voice, at least for some languages. **Settings → Voice → Natural voices** lets you choose, language by language. It is off until you turn it on.

**Choosing voices**

- **Download natural voices:** browse voices by language, play a recorded sample, and download. One voice per language is marked **recommended**: the clearest one in our tests that runs well on your phone. Voices that may be slow on your phone say so. Languages with many voices show their five best first, and a button shows the rest.
- **Voice for each language:** pick eSpeak or one of the language's natural voices. The first voice you download for a language is chosen for it.
- **Use natural voices:** one switch back to eSpeak everywhere, without losing your choices.
- **Voice engines:** turn off the kinds of voices you do not want, for a shorter download list. Voices you already have keep speaking.
- **Downloaded voices:** test or delete a voice, give it its own speed, and pick the speaker in voices that have several. Every change plays a sample. **Delete unused voices** removes every voice that no language or preset uses.
- **Import natural voices:** add Piper, sherpa-onnx, MMS, Tiny Voca, Kitten TTS 2, Paradee, Pocket TTS or Phonon voices you downloaded elsewhere, several at once, from files or shared from another app.
- **For screen readers:** eSpeak for single letters (on by default, for instant letters when moving by character), a natural voice speed relative to your eSpeak rate, a speaking style: Steady, Natural or Lively, and **Fuller voice sound** (on by default), which balances the tone of each voice.
- **Natural voices only (eSpeak off):** an advanced option for people who never want to hear eSpeak. It then reads only languages that have no natural voice, or steps in if a natural voice fails.

**The voices**

- [Piper](https://huggingface.co/rhasspy/piper-voices) voices for dozens of languages.
- Indian voices from SYSPIN and AI4Bharat Rasa, and one voice that reads nine Indian languages in a single 30 MB download. Odia, Manipuri, Sindhi, Sanskrit, Punjabi and Gujarati have small new voices of 22 to 30 MB.
- Kitten voices for English, German, Portuguese, Italian and Hindi, and Pocket voices for English (7 voices that start speaking almost at once).
- Ten Kale studio voices with character, eight in American and two in British English: newsreaders, a radio host, a detective, a film trailer narrator and more. They share one download of about 50 MB.
- Six Kokoro voices for long reading, such as books: four in American and two in British English. They share one download of about 100 MB, and each says "good for long reading" in the list.
- 42 Phonon voices for long reading, in the Android app only: 15 American, 15 British and 12 story characters, such as a pirate, a dragon and a wizard. They share one download of about 65 MB. There are 123 more in 14 other languages, such as Hindi, Arabic, French and Spanish, about 75 MB for each language. Their makers do not allow commercial use, so they show only after you turn on **Personal and non-commercial voices**.
- Small, quick Tiny Voca voices, most of them under 10 MB, for English, German, French, Spanish, Italian, Portuguese, Dutch, Finnish, Polish, Greek, Turkish, Russian, Belarusian, Kazakh, Uzbek, Hebrew, Arabic, Urdu, Bengali, Gujarati, Malayalam, Sinhala, Swahili, Indonesian, Vietnamese, Chinese, Korean and Japanese, and small voices for Persian.
- Paradee voices for Tamil and Brazilian Portuguese.
- Vetted community voices for languages the Piper catalog lacks, such as Tamil, Sinhala, Kurmanji and Latvian.

Every downloaded file is checked against its catalog checksum before it is used, and voices update themselves when a clearer version is published.

**How they fit with the rest of the app**

- **Same pronunciation.** Natural voices are fed by this app's own eSpeak NG, so its fixes carry over: Indian schwa rules, Indian numbering, symbol and emoji reading, and your dictionary.
- **Same settings.** Rate, rate boost, pitch, volume, pauses, sound enhancement, punctuation tones, and the per-language and per-app settings all apply.
- **Mixed languages.** Hindi words in English text go to your Hindi natural voice, and so on, following your choices for each script.
- **Never silent.** Until a voice has loaded, and if it ever fails, eSpeak speaks instead. Speech starts after the first phrase is ready, long texts play without gaps, and stopping speech stops the voice at once.
- **Quick to answer.** The voices you used last are loaded when the speech service starts, and short phrases a screen reader repeats ("Button", "Double-tap to activate") are replayed instantly.
- **Fits the phone.** Voices run on the phone's processor, keep more voices ready on phones with more memory, and give memory back when idle.
- **Works before unlock and offline.** Voices are stored with eSpeak's data, and speaking with them never uses the internet.

Japanese voices read kanji with a dictionary (14 MB) that downloads with the voice. Arabic voices that need vowel marks get them from a small file that downloads once.

Some Piper voices cannot be used: Chinese, Japanese, Thai and Hebrew ones made elsewhere that need their own phonemizers instead of eSpeak. The app says so before downloading. Natural voices are not offered on Wear OS.

---

## User dictionary

Your own pronunciations for words, names and abbreviations.

- A rule matches plain text, whole words only, or a regular expression, with or without matching case. A broken regular expression never stops speech.
- A rule can apply to one language or to all of them, and can read its word in another language's voice.
- Search makes long lists quick to browse.
- NVDA `.dic` files can be imported and exported, so your NVDA dictionaries carry over.

---

## Indian languages

The only changes that go beyond NVDA by default are here, and they apply to Indian voices only.

- **Indian English (`en-in`):** retroflex `t` and `d`, dental `th`, a merged `w` and `v`, single vowels in "face" and "goat", a clear `l`, and a full `r`.
- **Hindi, Urdu, Bengali, Kannada and related languages:** pronunciation fixes, including word-final vowel length, symbols named in the language itself instead of in English, and Urdu digits read aloud.
- **Manipuri (Meiteilon):** read in Meetei Mayek and in Bengali letters.
- **Indian numbering:** see [Numbers](#reading).

---

## Building

You need:

- JDK 17
- the Android SDK (compileSdk 37, minSdk 26)
- NDK 30.0.16248370
- CMake 3.22.1

Run these from `android/`:

```bash
./gradlew assembleDebug
```

```bash
./gradlew assembleRelease
```

The release build is signed when `android/keystore.properties` exists, and unsigned otherwise. APKs go to `android/build/outputs/apk/`.

The app supports Android 8.0 and newer (minSdk 26, targetSdk 37) on phones and Wear OS. Native libraries use 16 KB page alignment for Android 15 and later.

The NVDA add-on is built on Windows; see [CONTRIBUTING.md](CONTRIBUTING.md#building-the-nvda-add-on).

For architecture and contributor notes, see [CLAUDE.md](CLAUDE.md).

---

## Testing

### Unit tests (JVM)

More than 590 tests run on your computer, with no device needed. They cover the text pipeline, symbol and character names, dictionary formats, language detection, natural-voice input and audio processing:

```bash
./gradlew testDebugUnitTest
```

### Device tests

About 230 tests in `android/eSpeakTests/` run on a connected phone or emulator. They cover synthesis, settings, voice data, the text pipeline, Direct Boot storage, the dictionary and natural voices end to end:

```bash
./gradlew connectedAndroidTest
```

Running them uninstalls the app from the device when they finish, so back up your settings first.

### NVDA add-on tests

These run on Windows with Python, after building the add-on's engine. From the repository's main folder:

```bash
python nvda-addon/tests/testNaturalUnit.py
python nvda-addon/tests/testNaturalLoading.py
```

`nvda-addon/tests/runInNvda.py` then checks the built add-on inside a real NVDA, silently and beside the one you use; see [CONTRIBUTING.md](CONTRIBUTING.md).

---

## Contributing

Contributions are welcome. See [CONTRIBUTING.md](CONTRIBUTING.md) for:

- development setup
- code style (Java, C/C++)
- the pull request process
- NVDA parity requirements
- voice data changes

### Community

- [Code of Conduct](CODE_OF_CONDUCT.md)
- [Security Policy](SECURITY.md)
- **Problems, ideas and translation fixes:** [open an issue](https://github.com/animeshahilya/espeak-ng/issues/new/choose), in any language
- **Chat:** in the app, open **Backup and about**, then **About eSpeak NG Advanced**, and press **Give feedback**

---

## Security and privacy

Speech never uses the network. The app has the `INTERNET` permission for three things only:

- **Natural voices:** the voice list, samples and downloads, from `huggingface.co`, `github.com` and `rhasspy.github.io`. Every file is checked against its catalog checksum before use. If you have downloaded voices, the app also looks for newer versions of them, at most once a day.
- **App updates:** when you open the settings, at most once a day, it reads a small version file on `raw.githubusercontent.com`. The update itself downloads in your browser, from GitHub only.
- **Problem reports:** when the app crashes, freezes or fails to speak, it sends where in its code that happened, the app and Android versions and the phone model. Never what was read, your settings, or anything that identifies you. The reports become public issues in this repository. Turn them off in **Backup and about**.

What the engine reads is never stored, except in **Recent speech**: only while you have its Quick Settings tile, only in memory, and only for 5 minutes.

The NVDA add-on sends no reports. It uses the internet only for natural voices: the same voice files, the Japanese dictionary, and the speech runtime from `api.nuget.org`.

See [SECURITY.md](SECURITY.md) for reporting a vulnerability.

---

## License

- eSpeak NG: [GPL v3 or later](COPYING)
- getopt compatibility code: [BSD 2-Clause](COPYING.BSD2)
- Other bundled code keeps its own license, in its folder under `src/`: Barq, bzip2, Sonic, SpeechPlayer, UCD Tools and Zstandard
- NVDA add-on: its own code is GPL v2 or later (see its [license](nvda-addon/COPYING.txt))
- Hinglish word list (`android/data/hinglish/`): built by `android/tools/build_hinglish.py` from Google's [Dakshina dataset](https://github.com/google-research-datasets/dakshina), [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). English words were identified with CMUdict.
- Urdu word pronunciations (the generated block at the end of `dictsource/ur_list`): built by `android/tools/urdu/ur_from_hindi.py` from the same Dakshina dataset, [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/).
- Natural voices are not part of the app. Each is downloaded separately and keeps its own license.

Android is a trademark of Google LLC.

---

## Acknowledgments

- Upstream [espeak-ng/espeak-ng](https://github.com/espeak-ng/espeak-ng) for the core synthesis engine
- [NVDA](https://www.nvaccess.org/) for its symbol, emoji and character data and its eSpeak NG driver
- [Transifex translators](https://www.transifex.com/espeak-ng/espeak-ng-android/) for the app's translations
- Google's [Dakshina dataset](https://github.com/google-research-datasets/dakshina) for Hinglish and Urdu data
- [Piper](https://github.com/OHF-Voice/piper1-gpl) and the [piper-voices](https://huggingface.co/rhasspy/piper-voices) contributors, SYSPIN, AI4Bharat, KittenML, Kyutai, [Kokoro](https://huggingface.co/hexgrad/Kokoro-82M) and [Kokoro Turbo](https://huggingface.co/kirillvh/Kokoro-Turbo), [Kale](https://huggingface.co/KaleComputer/kale-tts-1-tiny), and the community voice authors for the natural voices
- [Barq](https://github.com/PlanetBlindTech/barq) for Arabic vowel marks
- [ONNX Runtime](https://onnxruntime.ai/) for running the natural voices
