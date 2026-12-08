# eSpeak NG Advanced for NVDA

This add-on adds **eSpeak NG Advanced** to NVDA's list of synthesizers. It is the eSpeak NG used by the eSpeak NG Advanced Android app, so NVDA and your phone sound the same.

It works like NVDA's built-in eSpeak NG: the same voices, variants, rate boost, settings ring and language switching. The difference is the pronunciation:

* Fixes for Indian languages: Hindi, Marathi, Urdu, Indian English (en-in) and others.
* Newer eSpeak NG fixes, and added languages such as Swiss German and Sardinian.
* Stylized letters (𝐇𝐞𝐥𝐥𝐨, Ｈｅｌｌｏ) are read as words instead of being spelled out.

NVDA's built-in eSpeak NG stays available, so you can switch between the two at any time.

## Using it

1. Install the add-on and restart NVDA.
2. Press NVDA+Control+S (Select synthesizer) and choose **eSpeak NG Advanced**.

Its settings are kept apart from the built-in eSpeak NG's, so changing one does not change the other.

## Better pronunciation

Voice settings has a **Better pronunciation** checkbox, off by default. On, Dutch, Swedish, Polish, Russian and 10 more languages use newer word fixes from eSpeak NG contributors. Off, every voice reads exactly as NVDA's built-in eSpeak NG.

## Natural voices for eSpeak NG Advanced (64-bit NVDA)

eSpeak NG Advanced can read the languages you choose with its natural voices: offline neural voices, the same ones the eSpeak NG Advanced Android app offers. There are 130 voices in 58 languages, including Hindi, Urdu, Bengali, Tamil, Kannada and the other Indian languages. eSpeak NG Advanced reads every other language, as before. They belong to this add-on only: NVDA's built-in eSpeak NG is not changed.

1. Choose eSpeak NG Advanced as your synthesizer, open NVDA settings and go to **Natural voices (eSpeak NG Advanced)**.
2. Pick a language and a voice. The first voice listed reads that language best; each shows its download size. Press **Listen** to hear it first.
3. Press **Download**. The first download also fetches the speech runtime (about 21 MB). You can close the settings while it downloads; NVDA says when the voice is ready.
You can press **Listen** at any time: before you download a voice it plays a short recording of it (as the Android app does), and after you download it the voice itself reads a sample.

The first voice you download for a language is used for it, and natural voices turn on. **Use for this language** and **Read with eSpeak NG** change who reads a language, and the **Read chosen languages with natural voices** checkbox turns them all off or on. **Delete voice** and **Delete all voices** free the space. Voices run on your computer; the internet is only used to download them. They are kept when the add-on is updated or removed; delete them first if you want the space back.

Text in another script (Hindi words inside English, for example) goes to that language's natural voice when it has one. Single characters (a whole Indian syllable counts as one), spelling, and numbers in voices that read letters stay with eSpeak NG Advanced. If a voice cannot load, eSpeak NG Advanced reads instead and the voice is tried again a minute later.

## Requirements

NVDA 2024.1 or later, 32-bit or 64-bit. Natural voices need 64-bit NVDA (2026.1 or later).

## Not included

The Android app's own number and symbol reading is not in this add-on. NVDA does its own symbol and number reading.

## License

The add-on's code is under the GNU General Public License version 2 or later. eSpeak NG is under the GNU General Public License version 3 or later. Source: <https://github.com/animeshahilya/espeak-ng>
