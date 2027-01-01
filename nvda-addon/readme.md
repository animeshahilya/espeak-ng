# eSpeak NG Advanced for NVDA

This add-on adds **eSpeak NG Advanced** to NVDA's list of synthesizers. It is the eSpeak NG of the eSpeak NG Advanced Android app, so NVDA and your phone sound the same.

It works like NVDA's built-in eSpeak NG: the same voices, variants, rate boost, settings ring and language switching. What differs is the pronunciation:

* Fixes for Indian languages: Hindi, Marathi, Urdu, Indian English (en-in) and others.
* Newer eSpeak NG fixes, and added languages such as Swiss German, Sardinian and Tajik.
* Stylized letters (𝐇𝐞𝐥𝐥𝐨, Ｈｅｌｌｏ) are read as words instead of being spelled out.

NVDA's built-in eSpeak NG stays available, so you can switch between the two at any time. The add-on's settings are in English and Hindi.

## Installing

1. Open the NVDA menu, then **Tools**, then **Add-on store**.
2. Go to the **Available add-ons** tab, search for **eSpeak NG Advanced** and choose **Install** from its actions.
3. Close the store and restart NVDA when it asks.
4. Press NVDA+Control+S (Select synthesizer) and choose **eSpeak NG Advanced**.

New versions show up in the store's **Updatable add-ons** tab, usually some time after they are released. To get one sooner, download the file ending in `.nvda-addon` from the [latest release](https://github.com/animeshahilya/espeak-ng/releases/latest) and open it while NVDA is running. Updating keeps your settings and the voices you downloaded.

Its settings are kept apart from the built-in eSpeak NG's, so changing one does not change the other.

## Voice settings

Beside NVDA's own eSpeak settings there are these, all off or neutral until you change them: **Pause length**, **Smoother sound** (a softer, less buzzy voice), **Sound enhancement**, **Pause before phrases** and **Read Hinglish** (Hindi typed in English letters). They have the same names as in the Android app.

**Read Japanese kanji** (64-bit NVDA) lets the Japanese voice read words written in kanji instead of saying "Chinese letter". It is off by default, and turning it on downloads a dictionary (14 MB) once.

## Better pronunciation

Voice settings has a **Better pronunciation** checkbox, off by default. When it is on, Amharic, Arabic, Belarusian, Dutch, English, Finnish, French, German, Greek, Haitian Creole, Hebrew, Kazakh, Lithuanian, Oromo, Pashto, Persian, Polish, Russian, Spanish, Swedish and Turkish use newer word fixes from eSpeak NG contributors. When it is off, every voice reads exactly as NVDA's built-in eSpeak NG.

## Natural voices (64-bit NVDA)

eSpeak NG Advanced can read the languages you choose with natural voices: offline, human-sounding voices, the same ones the Android app offers. There are 414 voices in 73 languages, including Belarusian, Hebrew, Lithuanian, Tatar, Central Kurdish, Hindi, Urdu, Bengali, Tamil, Kannada, Odia, Sindhi, Manipuri and the other Indian languages. eSpeak NG Advanced reads every other language as before. Natural voices belong to this add-on only; NVDA's built-in eSpeak NG is not changed.

1. Choose eSpeak NG Advanced as your synthesizer, open NVDA settings and go to **Natural voices (eSpeak NG Advanced)**. The page is always in the list; while another synthesizer is in use, it tells you how to switch.
2. Pick a language and a voice. The first voice listed reads that language best, and each voice shows its download size. Press **Listen** to hear it first.
3. Press **Download**. The first download also fetches the speech runtime (about 7 MB). You can close the settings while it downloads; NVDA tells you when the voice is ready.

**Listen** works at any time: before you download a voice it plays a short recording of it, as the Android app does, and after you download it the voice itself reads a sample.

The first voice you download for a language is used for it, and natural voices turn on. **Use for this language** and **Read with eSpeak NG** change who reads a language, and the **Read chosen languages with natural voices** checkbox turns them all off or on. **Delete voice** frees its space.

**Speed of this voice** makes the selected voice slower or faster than the others, and **Speaker** chooses who speaks in a voice with several speakers.

**How natural voices read** holds the settings of all natural voices, the same ones as in the Android app:

* **Natural voices speed**: one speed for all natural voices that have none of their own, compared with eSpeak NG at the same rate.
* **Speaking style**: Steady (even and clear, fewer glitches), Natural (as the voice was made) or Lively (more varied tone and rhythm). It changes Piper and Tiny Voca voices.
* **Fuller voice sound**: on by default. It balances the tone of each voice and brings out its soft sounds. Turn it off to hear the voices as they were made.
* **Keep single letters on eSpeak**: on by default. Turn it off to have letters read by the natural voice.
* **Natural voices only**: turns eSpeak off; it then reads only languages with no natural voice, or steps in if a natural voice fails.
* **Switch natural voices for words in other languages**: on by default. Turn it off to keep other languages' words with eSpeak NG Advanced.
* **Mixed-language options**: how readily speech switches voice, what reads one language's words inside other text, the language each script is read in, and whether Spanish, French, German, Italian and Portuguese phrases get their own voice.

**Manage voices** is about the voices on your computer:

* **Update downloaded voices automatically**: on by default. With it off, a voice with a newer version says "update available" in the list, and the **Update** button downloads it.
* **Make big Tiny Voca and Tiny Vanya voices start sooner**: takes about 100 MB more memory for each of them.
* **Import voices**: see below.
* **Voice engines**: turn off the kinds of voices you do not want, for a shorter list. Voices you already have keep speaking.
* **Delete all voices**.

**Import voices** adds voices you downloaded elsewhere, several at once if you like, from the same files as the Android app: Piper, sherpa-onnx, MMS, Tiny Voca, Kitten TTS 2, Paradee and Pocket TTS, as an archive or as the .onnx file picked together with its other files. If the files do not say which language it speaks, you are asked. A Pocket TTS voice is the .safetensors file its "export-voice" command makes, for its small English model.

Short phrases a voice has said once, such as "button" or a menu name, are spoken again at once without waiting for the voice.

Voices run on your computer; the internet is used only to download and update them and to play their samples. When a new version of the add-on has a better copy of a voice you downloaded, it downloads by itself, and the old copy speaks until the new one is ready. They are kept when the add-on is updated or removed, so delete them first if you want the space back.

The ten Kale voices, in American and British English, are studio voices with character: newsreaders, a radio host, a detective, a film trailer narrator and more. They share one download of about 50 MB.

The Kokoro voices, in American and British English, are made for long reading, such as books, and say so in the list. They share one download of about 100 MB.

Text in another script (Hindi words inside English, for example) goes to that language's natural voice when it has one. Single characters (a whole Indian syllable counts as one) and spelling stay with eSpeak NG Advanced. While a voice loads, or if it cannot load, eSpeak NG Advanced reads instead. If a voice does not work, NVDA says so with the reason.

### If a natural voice does not speak

* Check that NVDA is the 64-bit version, 2026.1 or newer: open the NVDA menu, then **Help**, then **About**.
* Check that **Read chosen languages with natural voices** is on, and that the voice is chosen for the language of your text.
* Listen for the reason NVDA gives, then [open an issue](https://github.com/animeshahilya/espeak-ng/issues/new/choose) with it, your NVDA version, and the log (NVDA menu, **Tools**, **View log**). The log can hold text NVDA read, so look through it before you share it.

## Requirements

NVDA 2024.1 or later, 32-bit or 64-bit. Natural voices need 64-bit NVDA 2026.1 or later.

## Not included

The Android app's own number and symbol reading is not in this add-on, because NVDA does its own.

## License

The add-on's code is under the GNU General Public License version 2 or later. eSpeak NG is under the GNU General Public License version 3 or later. Source: <https://github.com/animeshahilya/espeak-ng>
