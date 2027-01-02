# Change Log

1.  [espeak-ng](#espeak-ng)
2.  [espeak](#espeak)

## espeak-ng

The espeak-ng project is a fork of the espeak project.

### Unreleased (Android and NVDA add-on)

*  **Natural voices**:
   *  Pocket TTS voices have been removed from the Android app and NVDA add-on. On Android, already-installed Pocket voice files are cleaned up automatically and any language using one switches to your best remaining voice (or eSpeak).
   *  Phonon voices use less memory when switching between voices, respond faster while speaking, and take less space in the Android app.
   *  Faster startup, smoother streaming, and lower overhead for natural voices and text preparation.
*  **About**:
   *  New button in the Android app to join the Telegram channel for app news.

### 2.24 (Android and NVDA add-on)

*  **Natural voices**:
   *  104 more Piper voices, in 32 languages, are now a much smaller download and take less space: most went from 63 MB to 17 MB. They sound the same. If you already have one, the smaller copy replaces it by itself.
   *  Tiny Voca Urdu is now about 6 MB instead of 20, and the Gujarati and Malayalam Jahnavi voices about 2 MB instead of 5.
   *  Every natural voice can now be heard before downloading it. In the Android app, Phoebe, John, Anastasia, Denis, Nastya and five English Phonon voices had no sample.
   *  The Japanese voices Professor and Sae now read single letters and short words in capitals, such as "OK" and "URL". Before, they left many out or read them wrongly. They also read Greek signs such as "β", and letters with accents.
   *  The Hebrew voice now reads words in other alphabets, such as Russian, inside Hebrew text. Before, it left them out.
*  **NVDA add-on**:
   *  The same 104 Piper voices can now be downloaded in NVDA too, with the first natural voices there for Lithuanian and Tatar.

### 2.23 (Android and NVDA add-on)

*  **Natural voices**:
   *  43 new small Tiny Voca voices, each tested for clarity: 12 for English, 8 for Spanish, 7 for Polish, 4 for Uzbek, 2 each for Dutch, Bengali, Sinhala and Gujarati, and 1 each for Finnish, Russian, Kazakh and Malayalam. Many of them now top their language's list, and Sinhala is much clearer than before.
   *  First natural voices for Belarusian, a man and a woman. They put the stress of a word in the right place far more often than eSpeak's own Belarusian does. About 11 MB each.
   *  First natural voice for Hebrew, a man. He works out the vowels that are not written, and reads numbers, times and prices as words. About 27 MB.
   *  A new German man, Man 4, now tops the German list. He reads single words, such as buttons and menus, much more clearly than our other small German voices. About 8 MB.
   *  A new English woman, Pico F. At under 3 MB it is our smallest English voice, and one of the clearest.
   *  Two new Japanese voices, Professor and Sae, now top the Japanese list and read articles and longer sentences more clearly. They share an extra download of about 10 MB. The two older Japanese voices are still there.
   *  Phonon in 14 more languages, 123 voices: Arabic, Dutch, Finnish, French, German, Hindi, Italian, Japanese, Korean, Norwegian, Polish, Portuguese, Spanish and Swedish. Turn on "Personal and non-commercial voices" in Natural voices to see them: their makers do not allow commercial use. The voices of a language share one download of about 75 MB. In the Android app only.
   *  Six more voices under "Personal and non-commercial voices", in the Android app only: Phoebe HD, John and Anastasia for English, and Phoebe, Denis and Nastya for Russian. The three Emma voices have moved there too and are no longer offered in the NVDA add-on. If you already have one, it keeps working.
   *  Jay (Gujarati) and 14 Pocket voices (Anna, Bill Boerst, Charles, Cosette, Eve, Fantine, George, Jean, Marius, Mary, Michael, Paul, Peter Yearsley and Vera) are no longer offered, as they were often hard to understand. If you already have one, it keeps working.
   *  "Import natural voices" now knows which language a Phonon voice speaks and downloads what it needs. Before, every Phonon voice was added as an English one. A Phonon model you already have can be imported too: pick model.q8.gguf, config.json and tokenizer.json together.
   *  "Import natural voices" also takes Japanese chibi-tts voices, and says more clearly what is missing when a voice comes in two parts.
   *  Natural voices do less work for each phrase, so they use less battery.
*  **eSpeak voices**:
   *  Telugu: the t before s, as in "utsavam", can now be heard.
*  **Settings**:
   *  The Android app could crash when a page changed just as you opened one of its settings. It no longer does, and a quick second tap no longer opens the same window twice.
*  **App size**:
   *  The Android app is about 2 MB smaller to download.
*  **NVDA add-on**:
   *  Twice as many short phrases, such as "button", are kept ready in the same space, so more of them are spoken at once.

### 2.22 (Android and NVDA add-on)

*  **Natural voices**:
   *  42 Phonon voices for English, good for long reading: 15 American, 15 British and 12 story characters, such as a pirate, a dragon and a wizard. The list says what each one sounds like. They share one download of about 65 MB, and "Voice engines" can turn them off. In the Android app only for now.
   *  Three new voices for German, a woman and two men. They are the clearest German voices we have tested, and a very small download: about 2 MB for all three.
   *  New voices for six Indian languages. Odia gets two women and a man, all much clearer than the voice it had. Manipuri and Sindhi get their first natural voice, a woman each. Sanskrit gets its first woman, and Punjabi and Gujarati get a new man. Each is a download of 22 to 30 MB.
   *  Pocket voices start sentences sooner and read long texts about twice as fast. Voices you already have update by themselves, a download of about 25 MB. In the Android app only.
   *  "Import natural voices" also takes Phonon voices (.safetensors files). It knows a voice by what is in the file, whatever its name, and says what kind of voice it is.
   *  After an import, "Open voice" takes you straight to the voice, to hear it or choose it.
   *  Sound recordings, training files and RAR or 7-Zip files are now refused with the reason. They no longer stop the other files you picked.
   *  Voices that share one model file, imported together, are now all kept. Before, only the last one stayed.
   *  Natural voices could start to spell everything letter by letter, which sounded like gibberish, often right after you typed something. They now always read words as words.
   *  Text between < and >, such as an email address, was sometimes left out by natural voices. It is now always read.
   *  A voice you just downloaded could fail once because some of its files were still on their way. The app now waits for them.
   *  In the Android app, many voices for Indian languages took many seconds to start a very long text without a full stop. They now start much sooner.
*  **eSpeak voices**:
   *  "Better pronunciation" now covers 21 languages in place of 13. New are Amharic, Arabic, English, German, Greek, Hebrew, Kazakh and Spanish, and Dutch, French and Turkish got more fixes.
   *  New language: Manipuri (Meiteilon), in Meetei Mayek and in Bengali letters, with its numbers. Text in Meetei Mayek is also read inside other languages.
   *  Sindhi: the short vowels that are not written, the letters ٻ, ڏ, ڄ, ڳ and ٿ, and many common words are now said much closer to how they are spoken. No Sindhi speaker has checked it yet, so please tell us what still sounds wrong.
   *  Odia: words with the letter ୱ, such as ଦ୍ୱାରା, were spelled out letter by letter. They are now read as words.
   *  Dutch: long words made of several words now have the stress in the right place.
   *  Texts that mix languages start sooner, above all with Russian.
   *  In the Android app, words with a letter from another language, such as tšellomängija, were partly spelled out. They are now read as words, as in NVDA.
   *  The end of a long sentence could be spoken in the voice or language of the text after it. It now keeps its own.
   *  Very long words that are spelled out no longer lose their last letters.
   *  A Punjabi word inside Cantonese or Hakka text could make speech crash. It no longer does.
   *  After a capitalized word in another alphabet, such as a Russian name in English text, everything that followed was spoken too high. The pitch now goes back to normal.
   *  Single letters of another alphabet, such as a Bengali letter in Russian text, were often said wrong. They now sound as in their own language.
*  **NVDA add-on**:
   *  On some computers, NVDA and other programs stayed silent when you plugged your headphones in again. This add-on now closes the old connection first, so the sound comes back. We have not tried it with real headphones yet, so more testers are needed: please unplug yours and plug them in again while NVDA speaks, and tell us on GitHub whether the sound comes back.
   *  Natural voices read on from line to line without a gap. Before, the bigger ones, such as Kokoro, were silent for about half a second after every line.
   *  With "Keep single letters on eSpeak" off, the natural voice now reads the letters you type and move over. Before, eSpeak read them anyway.
   *  Natural voices use about a quarter less processor time on computers whose processor has 12 or more threads, and speak almost as fast as before.

### 2.21 (Android and NVDA add-on)

*  **Natural voices**:
   *  New and clearer voices for Chinese, Korean, Indonesian and Uzbek, a woman and a man each. They are small and quick to download.
   *  New voices for Bulgarian: two men and a woman, much easier to understand than the one before.
   *  Ten new Kale voices for English, studio voices with character: newsreaders, a radio host, a detective, a film trailer narrator and more. They share one download of about 50 MB, and "Voice engines" can turn them off.
   *  Five more small English voices: Ada, Assistant F, Promo M, and a woman and a man for News. Assistant F is one of the clearest voices we have tested.
   *  Two new voices for Kazakh, a woman and a man. They are clearer than the one before, start much sooner and are a small download.
   *  Two small, quick voices for German, a woman and a man.
   *  The English voices Tiny Voca F2 and M2 are a third of their size: 6 MB in place of 20. They sound the same.
   *  The two Tiny Voca voices for Portugal are a third smaller: 10 MB in place of 15. They sound the same.
   *  In the NVDA add-on most Tiny Voca voices start up to a fifth sooner. The big ones, for nine Indian languages and Russian, start about a quarter sooner on computers with 8 GB of memory or more. A checkbox under "Manage voices" turns that on or off.
   *  Languages with many voices, such as English, show their five best voices first. A button shows the rest. "Short voice lists" turns this off.
   *  "Speaking style" now works for Tiny Voca voices too. Steady makes their melody calmer and Lively makes it livelier. Chinese, Korean and Vietnamese voices stay as they are.
   *  "Voice for each language", where you choose which voice reads a language, was missing from the Natural voices page unless advanced options were on. It is back.
   *  Your voices are now listed by language name, with your phone's language first, as in the download list.
   *  Languages that start with an accented letter, such as Árabe in Spanish, are no longer at the end of the lists.
   *  Only voices of 20 MB or more still advise Wi-Fi.
   *  Your present voice stays. The new ones are in the list of natural voices.
   *  With the new Korean and Chinese voices, numbers, dates and times are read the way people say them.
   *  Some voices, such as Indonesian News, French Tom and Indian English Rahul, waited up to a third of a second before some words. They now start at once.
   *  New "Fuller voice sound", in Natural voices, Reading, and in the NVDA add-on. It balances the tone of each voice and brings out its soft sounds, with no loss of speed. It is on; turn it off to hear the voices as before.
   *  "Sound enhancement" now changes eSpeak alone. It was made for eSpeak's sound and made some natural voices duller.
   *  Korean and Japanese voices no longer say the word for a dash in the middle of YouTube, Wi-Fi, Gmail and other names.
   *  The phone kept two copies of most natural voices. It keeps one now, so they take about half the space. Voices you already have shrink the next time they speak.
   *  The app could freeze when you left a voice sample that was still playing or loading. It no longer does.
   *  On phones with little memory, the rest of a text could stay silent when another voice loaded at that moment. It is read now.
   *  A natural voice whose file got damaged gets itself working again. Before, eSpeak kept reading in its place until you deleted the voice.
*  **NVDA add-on**:
   *  The add-on did not start when the Windows user name had accented or non-English letters, such as José or Алекс. NVDA used another synthesizer instead. It works now.
   *  When headphones were unplugged or a remote session ended while NVDA was speaking, NVDA could stay silent until you pressed a key, or say that your voice does not work. It now goes on with the next words.
   *  A natural voice could refuse to start when the disk was full. It now speaks.
   *  NVDA could stay silent until you pressed a key when a setting changed while it was speaking, for example when a configuration profile switched on. It no longer does.
   *  NVDA said "Chinese (not supported)" before text that your natural voice then read. It no longer says that for any language a natural voice reads.
   *  When a download, a sample or an import fails, NVDA says why in plain words, and what you can do. These messages are in Hindi too.
   *  The voice list says the country where a language has voices from several, such as "Basel, Switzerland" for German. Better sounding versions say "enhanced".
   *  You can hear how far a download is: NVDA beeps for it as for any progress bar.
   *  When the sample of a voice takes a moment to arrive, NVDA says so.
   *  After you delete a voice, you stay at that place in the list. It used to go back to the first voice.
   *  "Delete all voices" could say that the voices were still in use when you had voices for several languages. It now deletes them.
   *  The two Kurdish languages have names of their own. Both were called Central Kurdish.
   *  Languages that start with an accented letter are no longer at the end of the list.
   *  Shortcut letters of our settings on NVDA's Speech page no longer clash with NVDA's own.
*  **Chinese**:
   *  Words with 儿 at the end, such as 这儿 and 一点儿, and words such as 穷, 兄 and 熊 are read. They came out as English letters before.
   *  切换, 重启, 重置, 换行 and other words of menus are said right.
   *  Natural voices say 50% as 百分之五十 and ¥99 as 九十九元.
*  **TalkBack**:
   *  When you close a dialog in the settings, TalkBack goes back to the row that opened it. It used to start again at the top of the screen.
   *  Speech rate, Pitch and the other sliders of the first page are one swipe each. They took three, and said their name and value again.
   *  When a voice has finished downloading, TalkBack goes to "Test voice", and says once that the voice is ready.
   *  After you delete a voice, TalkBack stays at that place in the list. It used to go back to the first voice.
*  **After an update**:
   *  Sometimes the app froze for half a minute, without speech, right after an update. It no longer does.
*  **32-bit phones (beta)**:
   *  A separate app for older phones that can't install the normal one. It has every eSpeak language and setting, but no natural voices.
   *  It finds its own updates, apart from the normal app.
*  **Problem reports**:
   *  On Android 8 to 11, more kinds of crash are now reported. As before, never what was read, and you can turn reports off in Backup and about.

### 2.20 (Android and NVDA add-on)

*  **Languages**:
   *  The whole app is now in Spanish, Brazilian Portuguese, French, German, Russian, Turkish and Arabic, as it already was in Hindi. If something reads oddly in your language, please tell us.
   *  On Android 13 and newer, you can choose the language of this app alone in Android's settings.
   *  New language: Tajik (тоҷикӣ), with its own letters ғ, ӣ, қ, ӯ, ҳ and ҷ, and numbers. If you speak it, please tell us what sounds wrong.
*  **Mixed languages**:
   *  With language detection on, the voice no longer jumps to another language and back: a short sentence like "Так." stays with the language of the sentences around it.
   *  Recognising Spanish, French, German, Italian and Portuguese phrases now also works while a voice of one of these languages reads, and finds English there too.
   *  In texts with several languages, natural voices no longer push each other out of memory, so eSpeak steps in less often.
*  **Numbers**:
   *  Numbers written in another script's digits, such as २०२४ in English text, are now read. They were skipped before.
   *  Many languages that skipped numbers or said them wrongly now read them, among them Ukrainian, Luxembourgish, Haitian Creole, Pashto, Hawaiian, Chuvash, Abkhaz and Guarani. If a number sounds wrong in your language, please tell us.
   *  Pocket voices read digits of every script.
*  **Japanese**:
   *  New "Read Japanese kanji" for eSpeak's own Japanese voice, which only said "Chinese letter". It is off by default, in Reading, Pronunciation, and downloads a dictionary (14 MB) once.
*  **Import natural voices**:
   *  Voices of every engine in the app can now be imported, Pocket TTS, Paradee and Japanese voices too.
   *  Pocket TTS voices you made with its "export-voice" work, if they are for its small English model.
   *  Files a voice needs but that you did not pick are downloaded when we have them.
   *  Some imported British English voices stayed silent. They speak now.
*  **Problem reports**:
   *  When the app crashes or a voice fails, it can now report that by itself, so it gets fixed sooner. A report says where in the app's code it failed, the app and Android versions and the phone model, never what was read. You can turn it off in Backup and about.
*  **Voices**:
   *  Six new Kokoro voices for long reading, such as books: Heart, Bella, Michael and Fenrir in American English, Emma and Fable in British English. They share one download of about 100 MB, and "Voice engines" can turn them off.
   *  Klatt 6 and the 139 character voices that use it, such as Edward 2, now need less processing power, with the same sound.
   *  A Pocket voice that keeps crashing is now switched off by itself, as the other natural voices already were, so eSpeak can speak instead.
   *  Speech no longer waits a moment while another Pocket voice is loading.
   *  Pocket voices keep the same loudness through longer text.
   *  After Android restarts the app, a long first sentence starts sooner with natural voices.
   *  The voice you need now loads before the voices kept ready for later, so it speaks sooner after a restart.
   *  Kitten voices speak long text a little faster.
*  **User dictionary**:
   *  When a rule cannot be saved, the reason now shows under the field that needs a change.
*  **NVDA add-on**:
   *  The language switching, number reading and import changes above are in the add-on too, and so are the Kokoro voices and Tajik.
   *  New "Read Japanese kanji" in NVDA's Speech settings, off by default.
   *  New in Mixed-language options: Spanish, French, German, Italian and Portuguese phrases inside other text, off by default.
   *  Natural voices now also work on computers where a Windows file they need was missing. Before, eSpeak kept reading and nothing said why.
   *  When a natural voice does not work, NVDA now says so, with the reason.
   *  The Natural voices page is always in NVDA's settings. While another synthesizer is in use, it says how to switch.

### NVDA add-on 1.3.1

*  NVDA's Speech settings open again while eSpeak NG Advanced is on. In versions 1.2.0 and 1.3.0 the page failed, and NVDA's settings could then not be opened or saved.
*  Phrases a natural voice has already spoken start at once again after NVDA restarts.
*  Natural voices no longer cut off the end of a sentence that has a long pause in it.
*  Some Indian language voices no longer garble the beginning of what they say.
*  The natural voices settings are in three groups: the voice for each language, how natural voices read, and managing voices. "Natural voices only" is on the page itself, every shortcut letter is used once, and deleting a voice asks first.
*  Mixed-language options choose what reads any language's words inside other text, not only the language selected on the page.
*  NVDA's Speech settings list pauses first, then pronunciation, then sound.
*  Natural voices you already have now really update by themselves when a better version is out; 1.3.0 said so, but they did not. You can turn this off in the natural voices settings, and a voice with a new version says "update available" there.
*  A download that fails or is cancelled no longer deletes the voice you already had.
*  NVDA no longer freezes when you open or use the natural voices settings during a download.
*  Speech no longer waits while another voice loads. If a voice is not ready in about a second, eSpeak reads until it is.
*  Long sentences no longer click or change loudness in the middle.
*  After a recorded sample, NVDA closes without delay.
*  Leftovers of old and interrupted downloads are cleaned up, so voices take less disk space.
*  A damaged settings file no longer stops the synthesizer from starting.
*  Read Hinglish and Pause before phrases now also work in 32-bit NVDA. Sound enhancement is no longer shown there, as it did nothing.
*  Klatt 6 and the 139 character voices that use it, such as Edward 2, now need less processing power, with the same sound.

### 2.19 (Android and NVDA add-on)

*  **TalkBack**:
   *  Speed, pitch and volume can be changed right on the settings page: swipe up or down on them, without opening anything.
   *  Pages, dialogs and values are no longer read twice, and dialogs start on their first control instead of the title.
   *  Voice variant, language search and other fields now say what is in them, not only their name.
   *  Samples are no longer talked over by "Playing sample".
   *  Settings rows say their position in the list.
   *  Dictionary rules are read more briefly, and can be previewed, edited or deleted from the actions menu.
   *  Lists of switches, like Everyday numbers and Sound enhancement parts, are now plain check boxes; TalkBack called them radio buttons, and some people could not swipe past the first one.
   *  After downloading a voice or refreshing the voice list, TalkBack stays on the page instead of losing its place.
*  **Natural voices**:
   *  New "Voice engines" choice: turn off the kinds of voices you do not want, and the download list gets shorter. Nothing is removed, and voices you already have keep speaking.
   *  New advanced option "Natural voices only" turns eSpeak off, for single letters too. eSpeak then reads only languages that have no natural voice, or steps in if a natural voice fails. It cannot be turned on while eSpeak is your default voice.
   *  The voice lists now start with the most accurate voices. For English the recommended voice is now tiny-voca, which is also small and quick.
   *  New tiny-voca voices, a woman and a man each, for French, Greek, Turkish, Urdu and Brazilian Portuguese. In our tests they are the most accurate voices for French, Greek, Turkish and Urdu.
   *  New small voices for Italian and Persian (a woman and a man in Italian, two voices in Persian) and three for Vietnamese. In our tests they make fewer mistakes than the voices we had, most of all in Vietnamese.
   *  New Japanese voices, a woman and a man. They read kanji, dates and counted things properly, and English words in between. Their dictionary (14 MB) downloads with the voice.
   *  Tiny-voca, Paradee and Pocket voices take less time to make speech, most of all in long text. Voices you already have update by themselves.
   *  Smaller downloads: the Google voices for Afrikaans, Gujarati, Sinhala and Tamil, two Kurdish voices and the Arabic voice ClArTTS need about a third of the space. Voices you already have update by themselves.
   *  Kitten voices start speaking sooner; they had become slower in 2.17. Voices you already have update by themselves.
   *  Added Natasha, a Russian voice. The Greek voice Rapunzelina is much clearer.
   *  Arabic voices Kareem and ClArTTS pronounce words much more accurately, start speaking sooner and use less memory. A small file downloads once for this.
   *  An imported Google voice for Kannada now says its "r" sounds correctly.
   *  Indian languages: a pause is no longer lost when there is no space after the full stop.
   *  Indian languages: 3.14 is read with its decimal point, not as two numbers.
   *  Downloading two voices at once no longer makes one of them fail.
   *  Your natural voices are no longer replaced by eSpeak after you leave the app's settings, or for short words like "है" inside a sentence.
   *  Voice lists are shorter to listen to: they say a voice's quality or country only when it tells you something.
   *  Clearer voice names, like "Tiny Voca Woman" instead of "Tiny Voca F".
   *  New "Delete unused voices" under Downloaded voices removes every voice that no language or preset uses. It lists them and asks first.
   *  Importing the same voice again no longer adds a second copy.
   *  Read Hinglish: names and English phrases stay in the English voice, and a first name and surname are read by the same voice.
*  **Languages**:
   *  The app's settings are now in Hindi.
   *  Better pronunciation now also covers French, Turkish, Oromo and Russian. In Russian it reads words typed with е instead of ё properly, like самолет and елка.
   *  Newer symbol names and letter descriptions from NVDA, with more languages covered.
*  **Settings**:
   *  Text and symbols is shorter: text cleanup is one row of check boxes, and so are the options for brackets, quotes and repeated symbols.
   *  Both kinds of language detection are together under Mixed languages, Language detection.
   *  Settings search finds each option inside a list of check boxes by its name.
   *  Deleting a preset now asks first.
   *  The About page is shorter and in plain words, and page titles are no longer cut off with large text.
   *  "Import a voice file" is now "Import natural voices". You can pick several voices at once, and any that could not be added are named with the reason.
   *  "Import voice or dictionary" is now "Import eSpeak voice or dictionary", and takes natural voice files too.
*  **Fixes**:
   *  One unusual letter, common in fancy text in posts, no longer garbles the rest of the sentence.
   *  In long paragraphs with dates, prices or web addresses, the highlighted word now matches the one being spoken.
   *  Reading prices, maths and shortened web addresses in long text starts sooner.
   *  Adding or editing a dictionary rule no longer closes the app.
   *  Back now works in the rule editor, and asks before losing your changes.
   *  Long text without punctuation is read to the end; some words used to be left out.
   *  Specially made text can no longer crash speech.
   *  Dictionaries now move between NVDA and the app in both directions, with their comments and rule types intact.
   *  Rupee amounts with a word after them, like ₹5 लाख or ₹2 crore, are read properly.
   *  "Ignore emoji" no longer drops signs like © and °, or breaks some Indian letters.
   *  2*3*4 keeps its multiplication signs.
   *  Searching the settings for something hidden by another setting no longer makes the screen restart again and again.
   *  Coming back to the app with a list of switches open no longer closes it.
   *  Dictionary search finds capital letters in every alphabet.
   *  Saving over a longer backup or dictionary file no longer damages it.
   *  Tasker: "+10" now works from the start, before you have changed the speed or pitch yourself.
*  **NVDA add-on**:
   *  Has the same speech fixes, including names, Kannada and missing pauses, and is safer with very long names and words.
   *  "Voice engines" in the natural voices settings chooses which kinds of voices are listed, and can turn eSpeak off, as in the app.
   *  Indian natural voices say the point in numbers like 3.14.
   *  Has the same new and faster natural voices as the app.
   *  Kitten voices take much less disk space.
   *  Several voices can be imported at once, and importing the same voice again no longer adds a second copy.
   *  The add-on is now in Hindi.
   *  Settings have the same names as in the app: Pause length, Smoother sound, Sound enhancement and Read Hinglish.

### 2.18 (Android and NVDA add-on)

*  **Natural voices**:
   *  Added Emma, natural voices for English (female and male) and Russian.
   *  Added a Telugu voice, Google, with 39 speakers.
   *  "Import a voice file" now also takes tiny-voca and Kitten TTS 2 voices. If a file holds several voices, choose one under Speaker.
   *  When an imported voice does not say its language, the list to choose from is much shorter and names each language once.
   *  The Welsh BU TTS and Serbian voices are clearer; installed copies update by themselves.
*  **Fixes**:
   *  When a natural voice cannot read something, eSpeak now reads it instead of leaving silence.
   *  Punctuation on its own no longer makes a click with some natural voices.
   *  Natural voices no longer add a bit of sound after speech is stopped.
   *  Pocket voices pause in better places at fast speeds.
   *  An imported voice is no longer put under the wrong language because its file name looks like a language code.
*  **NVDA add-on**:
   *  Every natural voice of the Android app is now in the add-on, with the recommended voice of each language first.
   *  Import voices you downloaded elsewhere, from the same files as the Android app: Piper, sherpa-onnx, MMS, tiny-voca and Kitten TTS 2. It asks for the language when the files do not say it.
   *  New voice settings: reading pace (how long pauses are), smoother harmonics, audio enhancer, pauses before phrases, and reading Hindi written in English letters.
   *  New natural voice settings: one speed for all natural voices, single letters read by the natural voice or by eSpeak, and options for text that mixes languages.
   *  Natural voices start speaking sooner, leave shorter gaps between sentences, and switch language without waiting.
   *  Loudness is more even between sentences and between voices, and voices take less memory.
   *  Indian language voices that read their own script now speak; before, eSpeak read the text instead. They and the Indian English ones also read numbers themselves.
   *  Arabic voices that need vowel marks now get them, and Lithuanian voices put the stress in the right place.
   *  In the settings, choosing a language lands on the voice you use for it.
   *  Samples stop when you close the settings or delete the voice, and "Delete all voices" shows the space really used.

### 2.17 (Android and NVDA add-on)

*  **Settings**:
   *  Settings are grouped by topic, and Back or turning the phone returns you to where you were.
   *  Volume and pitch variation now sit with speed and pitch. Pronunciation and Presets have their own pages, and all pause settings are together.
   *  New installs start like NVDA's eSpeak: punctuation at "Some", NVDA's normal speed, and capitals a little higher in pitch.
   *  Settings now show only what NVDA offers. Turn on "Show advanced options" for the rest; it is already on if you use any of them.
   *  "Reset to NVDA defaults" replaces "Apply recommended reading style".
   *  Fewer rows: number reading, sound enhancement parts and "Keep my rate, pitch, volume" are now one choice each, and the Indian language options sit together.
   *  Searching settings also finds the options hidden behind "Show advanced options", and lands on them with the switch on.
   *  With natural voices off, their pages and rows are hidden instead of greyed out; the sleep timer row now says whether it is off.
   *  In the language picker, Select all and Deselect all sit above the list, and the count always says how many languages are selected.
*  **Natural voices**:
   *  Uzbek now has a natural voice and appears in the natural voices language list.
   *  European Portuguese now has two light natural voices, and Swahili now leads with two light Kenyan voices.
   *  Added lightweight natural voices for Brazilian Portuguese, Tamil and Turkish, and updated the Turkish, Russian (Ruslan), Luxembourgish, German and Georgian voices.
   *  A natural voice that is still loading gets a moment to finish, so the first sentence no longer switches to eSpeak.
   *  Switching between Kitten voices now changes the voice you hear.
   *  Kitten voices take about a quarter of the storage they did.
   *  Capital letters read by a natural voice now get the pitch raise, beep or "capital" you chose.
   *  Arabic natural voices read ظ correctly again.
*  **Languages**:
   *  Added Coptic.
   *  Kurdish reads amounts before the currency ("€5" is "pênc euro") and ranges with "heta".
   *  Fixes for Kyrgyz, Uzbek, Russian, Hebrew, Arabic, Amharic, Tigrinya, Abkhaz, Cantonese numbers and English abbreviations such as "Mr.".
   *  Telugu and Tamil say a doubled consonant such as క్క or க்க as one long sound, not two.
*  **Fixes**:
   *  Fixed rare crashes when reading Roman numerals, empty punctuation groups, long words or inline phonemes.
   *  Fewer cases where speech stopped or hung after an error.
   *  Errors before speech starts (no voice chosen, the sleep timer, a failed start) now reach the reading app as errors instead of leaving it waiting forever.
   *  A natural voice that fails part-way through mixed text no longer repeats the part it already spoke.
   *  Updated natural voices now take effect at once, and a damaged downloaded voice file is replaced instead of staying broken.
   *  Settings and the user dictionary now really are included in Android's automatic backup and phone-to-phone transfer.
   *  Chinese, Cantonese, Afrikaans, Norwegian and Portuguese emoji are now named in their own language.
   *  Long decimal rupee amounts such as ₹10.567 are read in the right order, word highlights stay correct in long texts, and an imported dictionary rule can no longer freeze speech.
*  **NVDA add-on**:
   *  Includes this release's language fixes and new natural voices.
   *  Natural voice settings are no longer lost when two changes are saved at once.
   *  Switching synthesizers or deleting a voice while another loads no longer stops natural voices.
   *  "Better pronunciation" can no longer crash speech while it is being changed, slow speeds now work with Pocket voices, and long sentences no longer pause as if they ended mid-way.

### 2.16 (Android and NVDA add-on)

*  **Natural voices**:
   *  Central Kurdish (Sorani) now has a natural voice and appears in the natural voices language list.
   *  Two new light Russian natural voices, Tiny Vanya, a woman and a man. The woman is now the recommended Russian voice.
*  **Settings**:
   *  The user dictionary and a voice preset's options now close with a Close button instead of Back.
   *  The dictionary's add and edit window lines up with the other windows.
*  **NVDA add-on**:
   *  First release: eSpeak NG Advanced as an NVDA voice, with the app's pronunciation fixes. It sits beside NVDA's own eSpeak NG, which stays unchanged.
   *  On 64-bit NVDA it can read the languages you choose with the app's natural voices, downloaded from its settings.

### 2.15 (Android)

*  **Natural voices**:
   *  Added Afrikaans and Kurmanji Kurdish, and updated Arabic, Sinhala, Tamil and Gujarati with clearer new voices.
   *  Norwegian and Mandarin now match their natural voices when selected directly.
   *  Natural voices load two to three times faster.
   *  Two new light Russian natural voices, a woman and a man, clearer than the ones before.
   *  New light natural voices for Spanish, French and Arabic, clearer than the ones before, and two more for English.
   *  Clearer new versions of the Telugu Maya, Malayalam Meera, Polish MC Speech and Russian Irina voices.
   *  A new, clearer natural voice for Hindi, Bengali, Gujarati, Marathi, Punjabi, Tamil, Telugu, Kannada and Malayalam: one 30 MB download covers all nine. It is the recommended voice in each except Hindi; the earlier voices stay.
   *  The Hindi Kitten voices are much clearer at fast speech rates.
*  **Better pronunciation**:
   *  New setting in Text and symbols, off by default: newer word fixes from eSpeak NG contributors for Dutch, Swedish, Polish, Lithuanian, Finnish, Belarusian, Persian, Pashto and Haitian Creole. Off reads exactly like NVDA.
*  **Other languages**:
   *  Russian, Italian, Hungarian, Slovenian, Afrikaans, Latvian, Swedish, Polish and Dutch read many more words correctly, from the latest eSpeak NG.
   *  Mongolian r is a real rolled r.
*  **Urdu**:
   *  Numbers written in Urdu digits (۰ to ۹) are read aloud; before, they were skipped. The same fix applies to Sindhi and Pashto.
   *  ۲٫۵ is read as a decimal number, and years such as ۲۰۲۶ء and ۱۴۴۷ھ end with "isvi" and "hijri" instead of a letter name.
   *  +, =, ×, ÷, /, &, @, # and ° have Urdu names instead of switching to English.
*  **Kannada**:
   *  ರ sounds like a Kannada r, not an English one.
   *  Doubled consonants such as in ಅಕ್ಕ and ಹತ್ತು are said as one long sound.
   *  Number words are corrected, for example ಮೂವತ್ತು and ನಾನೂರು.
   *  Old letters such as ೞ and ೠ, and vowel signs typed in two parts, read correctly.
*  **Indian languages**:
   *  Bengali words such as পদ্ম, বিশ্ব, আত্মা, লক্ষ্মী and জ্ঞান are said the Bengali way: the ব or ম after a consonant doubles it instead of being spoken.
   *  ×, ÷ and ° are read in Hindi, for example 2×3 as "do guna teen".
   *  Bengali, Assamese, Gujarati, Marathi, Konkani, Nepali, Odia, Punjabi, Kannada, Malayalam, Tamil, Telugu, Sinhala and Sindhi name symbols such as +, =, ×, ÷, °, /, &, @ and # in their own language instead of switching to English or skipping them.
*  **Shan**:
   *  Numbers written in Myanmar digits are read aloud.
*  **Symbols**:
   *  Music notes have names, and Polish, Croatian, Belarusian and Luxembourgish symbol names follow NVDA's latest.
*  **Reliability**:
   *  Some very long SSML text no longer crashes the engine.
   *  Badly encoded text can no longer slip in hidden speech commands.

### 2.14 (Android)

*  **Natural voices**:
   *  New English voices: Pocket, 21 voices that start speaking almost at once on every phone.
   *  New Kitten voices for English, German, Portuguese, Italian and Hindi. Ananya is now the recommended Hindi voice.
   *  Urdu now offers tiny-urdu-tts, much clearer than the earlier voice.
   *  Clearer new versions of the Czech, French, Korean, Polish and Vietnamese voices.
   *  The download list marks one recommended voice per language, picked for your phone.
   *  Kitten voices answer single words almost three times faster and no longer fail on very long sentences.
   *  One app for every phone: the Snapdragon edition, Phonon and the Supertonic beta are gone, and every voice runs on the phone's processor. On update, their voices are removed and their languages move to another installed voice.
   *  The Portuguese voice Tugão's sample plays and downloads again.
*  **Reading**:
   *  Arabic and Urdu: a vowel mark before shadda no longer swallows or stretches the wrong sound.
*  **Fixes**:
   *  Updated for the latest Android version.

### 2.13 (Android)

*  **New languages**:
   *  Swiss German and Sardinian, plus the Algherese and Roussillon accents of Catalan.
*  **Natural voices**:
   *  New English voices: tiny-voca F2 and M2, small and quick to load.
   *  Lithuanian natural voices: Ingute and Reginute.
   *  Swiss German voices in eight dialects (Aargau, Basel, Bern, Graubünden, Lucerne, St. Gallen, Valais, Zurich), German Thorsten Scratch, Gujarati Nita and the first Odia voice, Ananya.
   *  15 voices update themselves to clearer new versions, among them Hungarian, Spanish, Finnish, Dutch, Italian, Nepali and US English HFC Female.
   *  Every voice is now listed on every phone. Voices that may be slow on yours say so.
   *  On Samsung flagships, Enhanced voices no longer say they may pause.
   *  A new Supertonic voice works right after download instead of waiting for its phone-specific files.
   *  On Snapdragon phones, new voices use the NPU from their first use.
*  **Sound**:
   *  New: Smoother sound, a softer and less buzzy eSpeak voice (Advanced, Sound). Off by default, so eSpeak still sounds exactly like NVDA.
   *  Five character voices are back to their own sound (Baby, Alien, Caveman, Chipmunk, Giant Monster), and Bill, Denture, George, Jason, Leann, Zira and Susan sound as designed again.
*  **Reading**:
   *  Fancy Unicode text such as 𝐇𝐞𝐥𝐥𝐨, ℍ𝕖𝕝𝕝𝕠 and fullwidth letters is read as words, not spelled out.
   *  Portuguese pronunciation goes back to the earlier rules, as NVDA did, after Brazilian users found the update worse.
   *  Hindi and Marathi name vowel signs when you move by character, and keep the final sound of words like अस्तित्व and महत्त्व.
   *  Hindi names with an English 's (कुलदीप's) are read in each language instead of being spelled.
   *  Bengali letters with a dot below are read correctly (পড়া, বাড়ি, হয়েছে).
   *  Long decimal numbers read properly in Russian, Italian, Hungarian and Kazakh.
   *  Polish abbreviations such as ul., tel. and nr, and Bosnian nj, read correctly. Kurdish says the decimal point properly.
   *  Symbol, character and emoji names updated from NVDA.
*  **Fixes**:
   *  Speech could stop responding right after the app updated. Fixed.
   *  Many rare crashes and freezes fixed in the speech engine, including long symbol names, long pauses in SSML and unusual text.

### 2.12 (Android)

*  **Mixed languages**:
   *  Recognise European languages adds Kurdish (Kurmanji), read by eSpeak's Kurdish voice.
*  **Natural voices**:
   *  Import MMS voices (Facebook's Massively Multilingual Speech), with voices for hundreds of languages.
   *  Open or share a voice file from another app to import it as a natural voice.
   *  More voice files import, such as Hugging Face downloads with a config.json and renamed files like "voice (1).onnx.json".
   *  Import messages say what is wrong, for example a missing settings file or a kind of voice the app can't use yet.
   *  Imported voices are named from the voice file, not the archive it came in.

### 2.11 (Android)

*  **Updates**:
   *  Google Play Protect no longer blocks the app. Update now opens the new version in your browser.
*  **Mixed languages**:
   *  New: Detect the language of each sentence. Arabic, Central Kurdish, Persian and Urdu, Russian and Ukrainian, Bengali and Assamese, Hindi, Marathi and Nepali are each read in their own language, also when you chose a language for the script and with natural voices off.
   *  Short Ukrainian and Russian sentences are told apart too, and one foreign word no longer switches a whole sentence.
   *  Recognise European languages now works with natural voices off and sentence by sentence inside English text, and adds Dutch, Polish, Turkish and Indonesian.
   *  Try your own text shows which voice reads each part.
*  **Emoji**:
   *  Choose the language of emoji names: the voice's, the words around them, or English. Each language can have its own choice in Speech by language.
   *  New: announce emoji without skin tones.
*  **Natural voices**:
   *  They use less battery: up to a fifth less processor work.
   *  Importing a voice asks which language it speaks when its files do not say.
   *  Fixed a rare problem that could stop the Arabic voice while it loaded.
*  **Other**:
   *  Tasker and other apps can change language detection, numbers and emoji settings.
   *  With code reading on, Russian bill amounts are no longer read digit by digit.

### 2.10 (Android)

*  **Natural voices**:
   *  They start speaking sooner, on every phone.
   *  Indian voices read numbers themselves instead of switching to eSpeak.
   *  Import your own voice: Natural voices, Import a voice file. Piper and Coqui voices from sherpa-onnx work.
   *  Kannada Vikram and Ananya are back, and smaller to download.
   *  Each SYSPIN and Rasa voice comes in one smaller, faster version. Your voices switch over by themselves.
   *  No more clicks or crackles mid-sentence, and the voice keeps its own pitch at the default setting.
   *  Steadier loudness in long text, and less hiss on Kannada Spoorthi.
   *  Speech no longer stops or falls back to eSpeak while another voice loads.
*  **Recent Snapdragon phones** (8 Gen 3, 8 Elite and 8 Elite Gen 5):
   *  New: 37 Phonon English voices that start almost instantly.
   *  Voices are ready on the NPU right after download, with no wait, and load faster.
   *  Kannada Vikram and Ananya run on the NPU too.
   *  If the NPU fails while speaking, the voice keeps talking.
   *  The Snapdragon download is half the size: 46 MB instead of 94.
   *  Supertonic voices (beta, off by default): 10 voices in each of 31 languages.
*  **New ways to control speech**:
   *  Speech by app: give any app its own speed, pitch, volume and punctuation.
   *  Speech by language: give each language its own speed, pitch, volume and voice, choose how readily speech switches language, and hear a pause or tone where it does.
   *  Recent speech tile: hear the last things apps said again, slowly or spelled out, or copy them. It replaces Reading history.
   *  Presets: save your voice setup and switch from a Quick Settings tile or Tasker.
   *  Tasker and other apps can change settings, if you allow it.
   *  The sleep timer stops reading apps at the chosen time and never silences TalkBack.
*  **Reading** (new options, off by default):
   *  Dates, phone numbers, temperatures, math, fractions, Roman numerals and more.
   *  Split joined words like getUserName.
   *  Recognise Spanish, French, German, Italian and Portuguese phrases inside other text.
   *  Sound enhancement, with a preview.
*  **Settings**:
   *  Simpler: the first page has the essentials, and rarely used options are under Advanced.
   *  Short descriptions with examples, and clearer icons.
   *  Search works again and takes you straight to the setting.
   *  Previews can play your own text.
   *  Voice variant files shared by NVDA users can be imported.
*  **Languages**:
   *  Indian numbers like 1,00,000 and ₹500 are read in the language itself.
   *  Better Hindi, Urdu, Malayalam and Punjabi pronunciation.
   *  Web links and email addresses stay whole in mixed-language text.
   *  Text an app marks as a language is read by that language's voice.
   *  A short pause after Indian, Arabic and Chinese punctuation, even with no space after it.
   *  Swiss German phonetic letters read correctly again.
   *  Updated symbol names from NVDA.
*  **App**:
   *  Update from inside the app: Backup and about, Check for updates.
   *  Faster start, and about 4 MB smaller.
   *  A shared dictionary or backup file can no longer freeze speech.
   *  Better with TalkBack, and many stability fixes.

### 2.9 (Android)

*  **Natural voices**:
   *  Voices take far less space: most are now about a quarter of the size and sound the same. Voices you already have shrink with the next voice update.
   *  Each voice keeps only one copy on the phone, about half the space it used before.
   *  New voices: a second Catalan voice (Ona, Enhanced), Emirati Arabic (female), and a second German and a second Italian speaker.
   *  Each language now offers its two best-sounding voices; voices you already have keep working.
   *  Better voices picked for Bengali, Malayalam and Nepali.
   *  Indian English Rahul is back in the English list, no longer mumbles long sentences, and reads single words and short labels at normal speed.
   *  English voices say single words and short labels more clearly.
   *  Short forms like OTP, UPI, KYC and FAQ are read letter by letter, phone numbers digit by digit, and app names like PhonePe, Zomato and Swiggy more clearly.
   *  Typing, deleting and moving by letter in Hindi and other Indian languages reads each letter clearly, including letters with vowel signs (कि), half letters (क्) and joined letters (क्ष).
   *  Arabic Kareem adds vowel marks before reading, so words come out right more often.
   *  Greek Rapunzelina reads short labels clearly.
   *  The full Indian voices respond faster, and their Compact versions are smaller.
   *  Numbers are no longer skipped by voices that cannot read them themselves.
   *  "Test voice" plays sound again.
   *  The experimental hardware acceleration switch is gone: it made natural voices slower. The Snapdragon version still runs voices on the NPU.
*  **Languages**:
   *  Hindi, Marathi, Nepali, Sanskrit and other Devanagari text is read by the right voice, sentence by sentence.
   *  Ukrainian, Russian, Serbian, Urdu, Persian, Assamese, Japanese and other languages that share a script are told apart.
   *  Greek can now be given its own language in Mixed-language text.
   *  Hindi words typed with a colon instead of the visarga (पुन:, दु:ख) are read correctly.
   *  eSpeak can read app and tech names like WhatsApp, GPay, UPI and OTP clearly: turn it on in Settings.
*  **Settings**:
   *  A new look, with settings grouped into cards.
   *  Preview buttons let you hear voice tuning, pauses, punctuation, numbers and mixed-language reading as you change them.
   *  Number reading mode can read digits, pairs or groups of three with a short pause between them.
   *  TalkBack: headings on every page, clear on and off descriptions for every switch, and sliders that move in small steps.
*  **Smaller app**: about 6 MB smaller to download, 17 MB smaller once installed, and about 30 MB less space used on the phone; every language still works right away.
*  **Fixes**: crashes, word highlighting and several TalkBack and settings fixes.

### 2.8 (Android)

*  **TalkBack & Accessibility**:
   *  Full supplementary Unicode code-point and emoji support for single-character navigation (`TextPreprocessor.isSingleCharacter`) preventing surrogate splitting.
   *  Screen-reader friendly preferences with heading semantics, live region announcements, and automatic focus management on sub-screen navigation.
   *  Added Pairs with pause and Triplets with pause number reading modes with in-screen sample preview.
   *  Interactive voice and number preview test buttons directly within settings screens.
*  **Platform & Toolchain Modernization**:
   *  Java 17 toolchain with modern Android Gradle Plugin and build-cache optimizations.
   *  Edge-to-edge Material 3 layout with `WindowInsetsControllerCompat`.
   *  Predictive back gesture support (`enableOnBackInvokedCallback="true"`, `OnBackPressedCallback`).
   *  16 KB ELF page-aligned native shared libraries for Android 15+.
   *  Removed deprecated APIs and window flag usage across activities and preference fragments.
*  **Concurrency & Stability**:
   *  Migrated background threads to managed daemon execution via `EspeakApp.runAsync()`.
   *  Atomic thread-safe cache (`CacheHolder`) in `ScriptLanguages` eliminating data races during multilingual voice switching.
   *  Resilient ICU regex error handling in `UserDictionary` protecting against invalid user syntax patterns.
   *  Safe ISO-3/ISO-2 locale code fallback in `Voice` and `TtsService` preventing missing resource crashes.
   *  Native punctuation list reset handling when null or empty.
*  **Multilingual & Audio**:
   *  Multilingual script switching enhancements for Korean Hanja, Greek script, Indic ligatures, hashtags, handles, and hyphenated compounds.
   *  Hardened Piper natural voice streaming, memory trimming, and phrase cache management.

### 1.53.0

new languages:
*  ab (Abkhaz) -- Marat Ionov
*  cop (Coptic) -- Kierán Meinhardt
*  crh (Crimean Tatar) -- Andyvladescu73
*  lij (Ligurian) -- Jean Maillard
*  mn (Mongolian) -- Battseren Badral
*  ps (Pashto) -- Hanif Rahman
*  rup (Aromanian) -- Andy Vladescu

updated languages:
*  de (German) -- Sur3
*  en (English) -- Fabio Lima
*  es (Spanish) -- Fabio Lima, Mateito
*  fa (Persian) -- ehsan esmaeeli
*  fr (French) -- Fabio Lima
*  he (Hebrew) -- Eyal Cohen
*  hu (Hungarian) -- Attila Hammer
*  ko (Korean) -- harmlessman
*  ku (Kurdish) -- austek
*  pt (Portuguese) -- Fabio Lima
*  ru (Russian) -- Alexander Epaneshnikov, AlexanderKhalmaktanov, Danstiv, kirill-jjj, mitrokun
*  sv (Swedish) -- Daniel Nylander
*  th (Thai) -- Samuel Thibault
*  tlh (Klingon) -- fionnlagh

bug fixes:
*  fixed Han ideographs under the Arabic voice being spelled as "Chinese letter" instead of read with the Mandarin translator -- uyt3ar
*  numerous buffer-overflow, out-of-bounds and memory-safety hardening fixes across number, clause, dictionary, letter-lookup, Roman-numeral, klatt and mbrola code (fuzzing-driven) -- Samuel Thibault, Rudi Heitbaum, Jiami Lin, Erik Chan
*  fixed infinite loop in rule matching with UTF-8 input -- Samuel Thibault
*  fixed loss of final input byte from stdin -- Samuel Thibault
*  fixed big-endian architecture support in libsonic -- Samuel Thibault
*  fixed fuzzing of MBROLA voices -- Samuel Thibault
*  improved error reporting in libpcaudio -- Samuel Thibault
*  warn when MBROLA or Klatt synthesis is not compiled in -- Samuel Thibault
*  fixed number handling for Slovak -- Samuel Thibault
*  handled fread errors and propagate ENS_UNEXPECTED_EOF in spect -- Rudi Heitbaum
*  fixed %x format specifier type mismatch in SSML parsing -- Rudi Heitbaum
*  fixed character classification to handle ZWJ and variation selectors -- Tamas Geczy
*  fixed silently dropped emoji descriptions in Chinese, Cantonese and Thai: dictionary replacement text is now word-segmented like normal input, with nested text replacements (hanzi to pinyin) -- Alexander Epaneshnikov
*  fixed dictionary replacement text that contains a word in another language being dropped or read as garbage (e.g. French "℗ 2020"); the word is now read in that language -- austek
*  fixed PATH_ESPEAK_DATA macro type -- Anthony DePasquale
*  added different voice identifier for Windows -- Charley3d
*  increased Sonic synthesis activation threshold -- Danstiv
*  fixed IPA/phoneme output ignoring prevPh/prevPhW conditions (regression since #2082): restores linking-j suppression after i-vowels, German r-flap, etc. -- Alexander Epaneshnikov
*  fixed reads of stale phoneme-table pointers after a mid-clause phoneme-table switch -- Alexander Epaneshnikov
*  fixed crash when synthesizing mixed-script text that switches phoneme table mid-clause (e.g. a Latin word or ordinal under a non-Latin voice) -- Alexander Epaneshnikov
*  fixed dictionary compilation leaking bogus entries from over-length list lines -- Ramees Muhammed
*  fixed a "//" comment after a hyphenated dictionary entry, such as Hungarian "(ORTT-től)", being read as part of the replacement -- austek
*  fixed Sinhala ZWJ conjunct clusters being read as separate letters instead of one conjunct -- Ramees Muhammed
*  fixed Arabic text being spelled letter-by-letter under non-Arabic voices -- Ramees Muhammed
*  fixed Russian decimal fractions to use feminine unit forms and numerators (e.g. "одна сотая", "две тысячных") -- Danil Kostenkov
*  added the `$nobreak` dictionary attribute: a dot after the word does not end the clause. English Mr, Mrs, Dr and Prof use it, so "Mr. Smith" now sounds like "Mr Smith" -- austek
*  fixed Kurdish (ku) word stress for the oblique plural suffix and for negated/imperative/preverb-prefixed verbs and subject pronouns -- austek
*  fixed Kurdish (ku) numbers from one billion up being read as "thousand million"; they now use milyar (10^9) and trilyon (10^12) -- austek
*  fixed the Kurdish (ku) number four being read "car" (dZ) instead of "çar" (tS) -- austek
*  fixed Kurdish (ku) numbers written with a dot as thousands separator and a comma as decimal separator ("1.502", "2,5"), which were read as decimals and as two separate numbers -- austek
*  fixed the Kurdish (ku) decimal point being read "xal" instead of "bêhnok" -- austek
*  fixed Kurdish (ku) amounts with a leading currency symbol being read currency first ("€5" is now "pênc euro", not "euro pênc") -- austek
*  fixed Kurdish (ku) number ranges being read without "heta" ("5-10" is now "pênc heta deh", not "pênc deh") -- austek
*  fixed flag emoji written without whitespace being spelled out codepoint by codepoint instead of read as country names -- Alexander Epaneshnikov
*  fixed subdivision flag emoji (England, Scotland, Wales) being read as "black flag" -- Alexander Epaneshnikov
*  fixed the first letter of emoji descriptions being dropped when it is a non-ASCII capital ("Казахстан" was read as "азахстан") -- Alexander Epaneshnikov
*  fixed hyphenated emoji descriptions losing everything from the hyphen on, which left flags such as 🇧🇫 silent in 84 languages -- Alexander Epaneshnikov
*  fixed word and phoneme event positions drifting past the audio they belong to at speech rates where libsonic compresses the output, which broke word-boundary highlighting for API callers -- Alexander Epaneshnikov

features:
*  matched ZWJ emoji sequences against multi-codepoint dictionary entries -- Alexander Epaneshnikov
*  added skin tone emoji support: sequences are spoken as the base name plus the modifier names -- Alexander Epaneshnikov
*  updated emoji and symbol data from CLDR 33.1 to CLDR 48.2 (Unicode Emoji 12..16) for 66 languages, with a new additive tools/update-emoji updater -- Alexander Epaneshnikov
*  added emoji and symbol pronunciation for 28 more languages from CLDR data (Hebrew, Ukrainian, Thai, Norwegian, Belarusian, Uzbek, Kazakh, Faroese, ...) -- Alexander Epaneshnikov
*  split emoji from adjacent words at clause tokenization -- Alexander Epaneshnikov
*  added emoji recognition support for dictionary lookup -- Tamas Geczy
*  added espeak_TextToPhonemesWithTerminator API function -- Jonathan McDowell
*  split a word where the script changes to a foreign one, so mixed-script tokens are translated per script instead of spelled out -- Ramees Muhammed

build:
*  removed autotools build system -- Alexander Epaneshnikov
*  skip fetching libsonic if not present -- Ed Beroset
*  fixed Windows build using stdlib.h _MAX_PATH -- Alexander Epaneshnikov
*  restored intended RPATH behavior in CMake configuration -- Nicolas PARLANT
*  configured CMake to use GNUInstallDirs -- Nicolas PARLANT
*  configured CMake to use libdir for .pc file installation -- Nicolas PARLANT
*  suppressed -Wformat-truncation warning for path buffer snprintf calls -- Rudi Heitbaum
*  fixed Emscripten compatibility in wctype.h and refactored CMake dependency handling -- nemb111
*  updated AGP and Gradle wrapper -- Alexander Epaneshnikov
*  set default ESPEAK_COMPAT to ON in CMake -- Bjørn Forsman
*  enabled position-independent code for sonic dependencies -- nihui
*  allowed build with CMake 4.0.0 -- Rudi Heitbaum
*  enabled intonation building during cross-compilation -- Rudi Heitbaum
*  fixed pthread detection with earlier glibc versions -- Matthias Reichl
*  added PATH_MAX support on Linux for file paths -- Rudi Heitbaum
*  fixed ucd library linking -- David Chiu
*  conditionally link CoreAudio frameworks on macOS -- thewh1teagle
*  fixed CMake to build MBROLA files when unavailable -- Sertonix
*  added CMake options for cross-compilation -- thewh1teagle
*  restored the fo (Faroese), kaa (Karakalpak) and xex dictionary builds under CMake -- Alexander Epaneshnikov

android:
*  fixed voice settings not being applied live when a slider is changed by a TalkBack gesture -- Amir Mahdi Fard
*  combined the voice parameter sliders into one dialog, keeping one dialog per parameter on Wear -- Amir Mahdi Fard, Alexander Epaneshnikov
*  added fallback to available voice when requested language is filtered out -- Alexander Epaneshnikov
*  implemented Wear rotary crown support for numeric preferences -- Alexander Epaneshnikov
*  removed ActionBar and tailored settings UI for Wear OS -- Alexander Epaneshnikov
*  gated Wear launcher via runtime toggle -- Alexander Epaneshnikov
*  refactored voice data extraction to TtsService -- Alexander Epaneshnikov
*  added rate-boost toggle for Android -- Alexander Epaneshnikov
*  added selectable supported languages in Android -- Alexander Epaneshnikov
*  fixed Android max speech rate -- Danstiv
*  removed compatibility fallback -- Ricardo Snoek-Valkenburg
*  updated Russian localization in Android app -- AlexanderKhalmaktanov

documentation:
*  updated documentation to replace autotools references with CMake -- Alexander Epaneshnikov
*  added SAPI5 engine project to README -- Beka Gozalishvili
*  added syntax highlighting instructions for vim -- Fabio Lima
*  added syntax highlighting instructions for nano -- Fabio Lima

### 1.52.0

attention! this is the last release witch support the autoconf build system. use cmake to compile espeak-ng.


*  added cmake build system  -- djphoenix
*  Added stress marks to phoneme events -- Rotem Dan

bug fixes:
*  a meny fixes to core C code -- djphoenix

android:
*  Added directBoot support -- beqabeqa473
*  Integrated ndk-build step into main gradle pipeline

updated languages:
*  ba (Bashkir) -- Andiv06
*  be (Belarusian) -- Andiv06, bespsm, Alaksiej Stankievič
*  cmn (Mandarin) -- Cameron Wong
*  en (English) -- Bill Dengler
*  es (Spanish) -- Sukil Etxenike, Rmcpantoja, gregodejesus
*  fa (Persian) -- MH
*  gn (Guarani) -- Andiv06
*  he (Hebrew) -- Omer I.S, Andiv06
*  it (Italian) -- Christian Leo Mameli
*  ja (Japanese) -- Karl Eick
*  kl (Greenlandic) -- Andiv06
*  ky (Kyrgyz) -- Andiv06, Valdis Vitolins
*  lv (Latvian) -- Valdis Vitolins
*  nog (Nogai) -- Andiv06, boracasli98
*  qdb (Lang Belta) -- Andiv06
*  qya (Quenya) -- Andiv06
*  quc (K'iche') -- Andiv06
*  ro (Romanian) -- Andiv06
*  ru (Russian) -- Kirill-jjj, a11cf0
*  shn (Shan Tay Yai) -- ronaldaug
*  tk (Turkmen) -- Andiv06
*  tr (Turkish) -- Gurbuzguven, Qchristensen
*  uk (Ukrainian) -- Andrij Mizyk
*  uz (Uzbek) -- Andiv06

new languages:
*  crh (Crimean Tatar) -- Andy Vladescu
*  en-Shaw (English, Shavian script) -- Luna Rose
*  ti (Tigrinya) -- Biniam Gebremichael
*  mto (Totontepec Mixe) -- Bill Dengler, Elizabeth Resendiz
*  fo (Faroese) -- Andras Eliassen, iSolveIT ApS and Setur.fo/Ravnur
*  kaa (Karakalpak) -- atabekm
*  xex (Xextan) -- Filomena Rocca

### 1.51

*  Add support for speechPlayer.
*  Add more tests to check the various parts of espeak-ng.
*  Various changes to clean up the codebase (Juho Hiltunen)
*  Remove support for l_length_mods language option
*  Restructure "option brackets" language option to "brackets" and "bracketsAnnounced"
*  Restructure "stressLength" and "stressAdd" language option
*  New Language option: "lowercaseSentence" for ending a sentence if a period is followed by a lower case letter
*  Add voice variants
*  Rename zh to cmn (Mandarin)
*  Rename zhy to yue (Cantonese)
*  cmn (Mandarin) now assumes all latin characters all English text
   Use cmn-latn-pinyin for interpreting latin characters as pinyin
*  Update list of voice varants for Android application
*  Add Chromium extension (guest271314)
*  Replace `ieee80.c` by a free software implementation (Ulrich Müller)

bug fixes:
*  Fix reading malformed SSML (Christopher Brannon)
*  Fix memory allocation (Christopher Brannon)
*  Fix building and phoneme compilation (John Bowler)
*  Fix build scripts for Android (Peter Vágner, Minas Tirith Citizen)

documentation:
* Add documentation about voice and language options.
* Add documentation about dictionary flags.

updated languages:
*  ar (Arabic) -- king-dahmanus
*  ba (Bashkir) -- boracasli98, Valdis Vitolins, Juho Hiltunen
*  cmn (Mandarin) -- Silas S. Brown, Rongcui Dong, Icenowy Zheng, Juho Hiltunen
*  de (German) -- Karl Eick, Henry Krumb
*  el (Modern Greek) -- Reece Dunn (support for variant Greek letter forms)
*  en (English) -- Steven Presser, Ben Talagan
*  eo (Esperanto) -- AlsoScratch
*  eu (Basque) -- agonzalezd
*  fa (Farsi/Persian) -- Shadyar Khodayari
*  ga (Gaelic (Irish)) Chen, Chien-ting
*  grc (Ancient Greek) -- Reece Dunn (support for variant Greek letter forms)
*  hak (Hakka Chinese) -- Juho Hiltunen
*  haw (Hawaiian) -- Juho Hiltunen
*  ka (Georgian) -- Juho Hiltunen
*  kok (Konkani) -- Juho Hiltunen
*  nb (Norwegian Bokmål) -- Juho Hiltunen
*  nci (Classical Nahuatl) -- Juho Hiltunen
*  hy (Armenian) -- tigransimonyan
*  ia (Interlingua) -- nesrad
*  it (Italian) -- Christian Leo
*  ja (Japanese) -- fukuen, Juho Hiltunen
*  jbo (Lojban) -- Juho Hiltunen, xunsku
*  lv (Latvian) -- Valdis Vitolins
*  mi (Māori) -- boracasli98
*  py (Pyash) -- Andrii Logan Zvorygin
*  shn (Shan Tay Yai) -- ronaldaug
*  tr (Turkish) -- boracasli98, SeanTolstoyevski
*  ur (Urdu) -- Ejaz Shah
*  uz (Uzbek) -- boracasli98, Valdis Vitolins, Andiv06
*  yue (Cantonese) -- Andiv06

new languages:
*  be (Belarusian) -- Sergei B
*  chr (Cherokee) -- Michael Conrad
*  cv (Chuvash) -- boracasli98, Valdis Vitolins
*  en-us-nyc (English, New York City) -- Richard Calvi
*  haw (Hawaiian) -- Valdis Vitolins
*  he (Hebrew) -- boracasli98, Valdis Vitolins
*  io (Ido) -- José Miguel López, Valdis Vitolins
*  lb (Luxembourgish) -- Marco Barnig, Valdis Vitolins
*  ltg (Latgalian) -- Valdis Vitolins
*  nog (Nogai) -- boracasli98, Valdis Vitolins
*  piqd (Klingon) -- Valdis Vitolins
*  qu (Quechua) -- Valdis Vitolins
*  qdb (Lang Belta) -- Da Def, Valdis Vitolins
*  qya (Quenya) -- Lucas Werkmeister
*  sjn (Sindarin) -- Lucas Werkmeister
*  smj (Lule Saami) -- Katri Hiovain, Sebastien Le Maguer
*  th (Thai) -- Valdis Vitolins
*  tk (Turkmen) -- boracasli98, Valdis Vitolins
*  ug (Uyghur) -- boracasli98, Valdis Vitolins
*  uk (Ukrainian) -- Valdis Vitolins

### 1.50 - 2019-11-29

*  Add a `--disable-rpath` option to prevent libtool hardcoding rpaths in the executable.
*  Renamed the `hy-arevmda` language to `hyw`, following the 2018-03-30 change to the
   BCP 47 language subtag registry making the newly registered `hyw` language code the
   preferred value for `hy-arevmda`. This change keeps support for detecting the
   `hy-arevela` and `hy-arevmda` language tags.
*  Support any length replacement rule strings for the source part of the rule (replacing
   from the 'source' string to the 'target' string).
*  Add more tests to check the various parts of espeak-ng.
*  Various changes to clean up the codebase.
*  Fix various compiler warnings (`-Winitialized`, `-Wmissing-prototypes`, `-Wreturn-type`,
   and `-Wunused`).

security:

*  Fix several crashes in the emoji support.
*  Fix several static analysis issues detected by Coverity Scan.
*  Fix several static analysis issues detected by Microsoft Visual C++ `/analyze`.
*  `oss-fuzz` support for the SSML logic.
*  Fix running `make check` with `-fsanitize=address` (LLVM AddressSanitizer).

documentation:

*  document the Kirshenbaum phoneme transcription scheme (used as the basis of espeak phonemes).
*  document the X-SAMPA phoneme transcription scheme.
*  document the Conlang X-SAMPA phoneme transcription scheme.

emoji:

*  Update the emoji to Unicode 11.0.
*  Update the emoji translations to CLDR 33.1.
*  gd (Scottish Gaelic)
*  sd (Sindhi)
*  yue (Chinese (Cantonese))

new languages:

*  ba (Bashkir) -- tc-dl, Valdis Vitolins
*  hak (Hakka Chinese) -- Chen Chien-ting
*  ht (Haitian Creole) -- Valdis Vitolins
*  kk (Kazakh) -- boracasli14, Valdis Vitolins, Andiv06
*  py (Pyash) -- Logan Streondj
*  quc (K'iche') -- Valdis Vitolins
*  ru-lv (Russian Latvia) -- Valdis Vitolins
*  shn (Shan Tay Yai) -- ronaldaug
*  uz (Uzbek) -- Valdis Vitolins

updated languages:

*  af (Afrikaans) -- Christo de Klerk
*  ar (Arabic) -- Valdis Vitolins, Mark Readdie, Hesham Assabahi
*  cmn (Chinese Mandarin) -- materia-cccp
*  de (German) -- Reece Dunn, Karl Eick
*  en (English) -- Reece Dunn
*  fa (Farsi/Persian) -- Shadyar Khodayari
*  fi (Finnish) -- Juho Hiltunen
*  fr (French) -- Shallowmallow, Karl Eick, maiido, Reece Dunn
*  ku (Kurdish) -- rojanu
*  it (Italian) -- chrislm
*  lv (Latvian) -- Valdis Vitolins
*  my (Myanmar/Burmese) -- Min Maung
*  ru (Russian) -- Valdis Vitolins, Reece Dunn
*  sd (Sindhi) -- Ejaz Shah
*  ur (Urdu) -- Ejaz Shah
*  vi (Vietnamese) -- Anh Hoang Nguyen

### 1.49.2 - 2017-09-24

*  Provide more validation when reading phoneme tables and voice/language files.
*  Removed support for phoneme equivalence tables. These were disabled in the
   French and German language files.
*  Allow pre- as well as post-jump rules in dictionary files.
*  Support building the Windows version with Visual Studio 2013.
*  Use language and accent names consistently across the language files.
*  Group the encoding handling into a single place with a clean interface and tests.
*  Support all ISO 8859 encodings.
*  Support for multi-word text replacements in language dictionaries.
*  Support compiling `_emoji` dictionary files if present.

bug fixes:

*  Fix running `make clean ; make`.
*  Fix reading stdin buffers larger than 1000.
*  Fixed various language and parent BCP 47 codes (`jp` is now `ja`).
*  Fixed several crashes and bugs in `espeak_SetVoiceByName/Properties`.

new languages:

*  bpy (Bishnupriya Manipuri) -- Vardhan
*  fr-CH (French (Switzerland)) -- Claude Beazley
*  kok (Konkani) -- Vardhan
*  mi (Māori) -- Graham Oliver
*  sd (Sindhi, Arabic script) -- Vardhan, Ejaz Shah

updated languages:

*  af (Afrikaans) -- Christo de Klerk
*  de (German) -- Valdis Vitolins
*  du (Dutch) -- Leonard de Ruijter
*  en (English) -- Reece Dunn. Thanks to Kendell Clark for identifying mispronunciations.
*  fa (Farsi/Persian) -- Shadyar Khodayari
*  fr (French) -- Valdis Vitolins; Reece Dunn
*  gu (Gujarati) -- Vardhan
*  hi (Hindi) -- Vardhan
*  it (Italian) -- chrislm
*  ky (Kyrgyz) -- JRMeyer
*  lv (Latvian) -- Valdis Vitolins
*  mk (Macedonian) -- Reece Dunn. Updated the romanization support:
   *  Don't map đ and ć to Serbian ђ and ћ (use Macedonian ѓ and ќ instead).
   *  Support additional romanizations: ISO 9, BGN/PCGN, Cadastre, and MJMS/SSO.
*  mr (Marathi) -- Vardhan
*  or (Oriya) -- Vardhan
*  ur (Urdu) -- Ejaz Shah

Unicode Emoji support (from the Unicode Emoji 5.0, and CLDR 31.0.1 data files):

*  af (Afrikaans)
*  am (Amharic)
*  ar (Arabic)
*  az (Azerbaijani)
*  bg (Bulgarian)
*  bn (Bengali)
*  bs (Bosnian)
*  ca (Catalan)
*  cs (Czech)
*  cy (Welsh)
*  da (Danish)
*  de (German)
*  el (Greek)
*  en (English) -- American
*  es (Spanish)
*  et (Estonian)
*  eu (Basque)
*  fa (Farsi/Persian)
*  fi (Finnish)
*  fr (French)
*  ga (Irish Gaelic)
*  gu (Gujarati)
*  hi (Hindi)
*  hr (Croatian)
*  hu (Hungarian)
*  hy (Armenian)
*  id (Indonesian)
*  is (Icelandic)
*  it (Italian)
*  ja (Japanese)
*  ka (Georgian)
*  kn (Kannada)
*  ko (Korean)
*  ky (Kyrgyz)
*  lt (Lithuanian)
*  lv (Latvian)
*  mk (Macedonian)
*  ml (Malayalam)
*  mr (Marathi)
*  ms (Malay)
*  my (Myanmar/Burmese)
*  ne (Nepali)
*  nl (Dutch)
*  or (Oriya)
*  pa (Punjabi)
*  pl (Polish)
*  pt (Portuguese) -- Brazil
*  ro (Romanian)
*  ru (Russian)
*  si (Sinhala)
*  sk (Slovak)
*  sl (Slovenian)
*  sq (Albanian)
*  sr (Serbian)
*  sv (Swedish)
*  sw (Swahili)
*  ta (Tamil)
*  te (Telugu)
*  tr (Turkish)
*  ur (Urdu)
*  vi (Vietnamese)
*  zh (Chinese)

### 1.49.1 - 2017-01-21

*  Vim syntax support for rule files.
*  Replace `ieee80.c` with the implementation at
   http://www.realitypixels.com/turk/opensource/ToFromIEEE.c.txt for Debian
   open source license compliance.
*  Documentation updates.
*  Emscripten support.
*  Merged the Android port into the main espeak-ng codebase.
*  Extend `--compile-phoneme` to support specifying the source directory for
   phoneme files.
*  Support using any directory as the data home, not just `espeak-ng-data`.
*  Don't install the `default` voice: use `en` as the default voice.

__NOTE:__ The merger of the Android code is currently experimental. It is
missing support for recognising Unicode characters.

bug fixes:

*  Fix `.Lnn` rule groups to allow groups above 62.
*  Fix reporting the eSpeak NG version in the `--version` string and Windows
   installer.
*  Fix a crash when calling `LoadDictionary` when using clang.
*  Threading fixes and Mac OSX portability for the fifo and event code.
*  Fixes for running the spect code on big-endian architectures.
*  Fix determining the voice directory when installing the 32-bit Windows
   binaries on a 64-bit Windows system.
*  Fix a regression with the saved parameter logic.
*  Reduce the default buffer length to 60mS to improve latency.
*  Don't override buffer length when using espeak-ng for audio.
*  Fix detecting doubled consonants when using Unicode characters.
*  Fix speaking `1,,2`, etc. in languages that use `,` as a decimal separator.

updated languages:

*  af (Afrikaans) -- Christo de Klerk
*  en (English) -- Valdis Vitolins
*  fa (Farsi/Persian) -- Shadyar Khodayari
*  it (Italian) -- chrislm
*  ky (Kyrgyz) -- JRMeyer
*  lv (Latvian) -- Valdis Vitolins
*  tr (Turkish) -- Valdis Vitolins

new languages:

*  ar (Arabic) -- Taha Zerrouki
*  jp (Japanese) -- Reece Dunn (NOTE: Hiragana and Katakana only.)

### 1.49.0 - 2016-09-10

*  Support the `--compile-mbrola` command-line option.
*  Support the `--compile-phonemes` command-line option.
*  Support the `--compile-intonations` command-line option.
*  Support SSML &lt;phoneme alphabet="espeak" ph="..."&gt; tags.
*  Added man files for the `speak-ng` and `espeak-ng` command-line programs.
*  Created a companion espeak-ng API to provide more detailed error codes and
   provide access to the new espeak-ng functionality.
*  Fixed many logic and security issues reported by clang scan-build, Coverity
   and msvc /analyze.
*  Group languages by their language family and use BCP47 compliant names.
*  Support for Windows and BSD platforms.
*  Removed support for WinCE, MS-DOS and RiscOS.
*  Add support for `maintainer` and `status` field in voice files for tracking
   voice maintenance.
*  Vim syntax highlighting for espeak dictionary (list and rules) files.
*  Support reading input from named pipes.
*  Fix wav file truncation when reading multiline text from stdin or a named pipe.

build:

*  Build the code with a C99 compiler, instead of a C++ compiler.
*  Provide a pkg-config file (patch by Luke Yelavich).
*  Use -fPIC to support sparc/sparc64 architectures.
*  Removed the local portaudio header files.
*  Use the system's sonic library and header files.
*  Output phoneme compilation errors to stderr.
*  Generate build failures if building phoneme, intonation or dictionary files
   contain errors.
*  Provide modern Visual Studio project files to build eSpeak NG on Windows,
   with a WiX-based project to create an MSI installer.
*  Use the NetBSD `getopt_long` implementation on Windows.

restructuring:

*  Moved the library code to `src/libespeak-ng`.
*  Renamed `espeak` to `espeak-ng`.
*  Renamed `speak` to `speak-ng`.
*  Use the `libespeak-ng` API in `speak-ng` using a shared implementation with
   `espeak-ng`.
*  Moved the code to build the mbrola voice data, phoneme tables and intonation
   data to libespeak-ng.
*  Removed the `espeakedit` program and the associated wxWidgets dependency.
*  Removed the platforms directory and approaching portability in a similar way
   to how libressl handles portability.
*  Converted the documentation to markdown.
*  Group the Windows and POSIX mbrowrap code to provide the `mbrowrap.h`
   implementation in a single place.
*  Replaced the audio APIs with PCAudioLib to improve portability of the audio
   and to share that across different projects.
*  Reworked the synchronous audio to share the code paths with asynchronous
   audio.

cleanup:

*  Removed unused/empty internal header files.
*  Removed unused and commented out code.
*  Reformatted the code to use a consistent style and indentation.
*  Fixed many GCC and clang warnings.
*  Improved the error handling within the codebase to report the underlying
   error where possible.
*  Inlined several wrapper methods that were adding little/no value.

updated languages:

*  en (English) -- Thanks to Kendell Clark for identifying mispronunciations.
*  el (Greek) : improved polytonic Greek support
*  es (Spanish) : ChrisLeo (improved intonations)
*  fa (Persian) -- Shadyar Khodayari
*  fr (French) -- Thomas Guillory
*  ga (Irish Gaelic) -- Jim Regan
*  it (Italian) -- ChrisLeo
*  lv (Latvian) -- Valdis Vitolins

new languages:

*  gn (Guarani) -- ChrisLeo
*  ky (Kyrgyz) -- JRMeyer
*  mb-br2 (Brazillian Portuguese)
*  mb-de\* (German) : extend support coverage of the German MBROLA voices
*  mb-lt1 (Lithuanian) -- embar
*  mb-lt2 (Lithuanian) -- embar
*  mt (Maltese)
*  my (Myanmar/Burmese) -- Min Maung, Lwin Moe
*  tn (Setswana)
*  tt (Tatar)

## espeak

The espeak project was developed by Jonathan Duddington.

This history log is for a fork of the espeak project maintained by Reece H.
Dunn. This project was designed to:

1.  Make it easier to build espeak on POSIX systems.
2.  Keep track of the source code releases that differed from the releases
    in the subversion repository.

### 1.48.11 - 2014-08-31

*  Support building the MBROLA voice files.
*  mbrola/de6 support for syllabic m and syllabic n.

### 1.47.14 - 2013-12-03

*  Support building with the extended Chinese and Russian dictionary data.

### 1.47.13 - 2013-10-22

updated languages:

*  om (Oromo)

### 1.47.12 - 2013-10-12

*  Added the NVDA voice variants.
*  Do not crash if `espeak_SetPunctuationList` is called with a NULL
   punctuation list.
*  Fix a segfault in `GetTranslatedPhonemeString`.

new languages:

*  om (Oromo)

build:

*  Support the `--with-async` configure option.
*  Support the `--with-sonic` configure option.
*  Support the `--with-mbrola` configure option.
*  Support the `--with-klatt` configure option.
*  Support the `--with-sada` configure option.
*  More build improvements.

### 1.46.23 - 2012-09-11

*  Converted the build to use autotools.

### 1.46.11 - 2011-12-31

*  Support building all the voice dictionaries.
*  More build improvements.

### 1.43.46 - 2010-06-28

*  Initial build changes to make it easier to build espeak on POSIX systems.
