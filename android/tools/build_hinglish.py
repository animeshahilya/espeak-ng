#!/usr/bin/env python3
"""Builds data/hinglish/hi.tsv, the word list HinglishReader uses.

Source: Google's Dakshina dataset (CC BY-SA 4.0),
https://github.com/google-research-datasets/dakshina - the Hindi
romanization lexicon (hi/lexicons/hi.translit.sampled.train.tsv) plus the
word-aligned romanized sentences (hi/romanized/hi.romanized.rejoined.aligned.tsv),
leaving out the official test sentences so they stay usable for scoring.

English words come from CMUdict: a Latin spelling that is also an English
word ("main", "to", "ho") is flagged 1, and the app only converts those in
a sentence that is mostly Hindi. Hindi grammar words ("hai", "kya", "mera")
are flagged 2: they are what proves a sentence Hindi. Names and borrowed words
are in the list too ("priya", "office"), so on their own they prove nothing.

Usage: build_hinglish.py DAKSHINA_HI_DIR CMUDICT OUT_TSV [--min-count N]
Output lines: roman<TAB>devanagari<TAB>0|1|2, sorted.
"""
import argparse
import collections
import re
import sys

LATIN = re.compile(r"^[a-z]+$")
# Devanagari minus the danda and double danda (U+0964/U+0965), so "है।" -> "है".
DEVA = "ऀ-ॣ०-ॿ"
STRIP = re.compile(rf"^[^\w{DEVA}]+|[^\w{DEVA}]+$")

# Chat Hindi the Wikipedia-based data gets wrong or lacks. "main" there is
# mostly में ("in"); in messages it is almost always मैं ("I"). The rest are
# common chat spellings and shortcuts.
CHAT_WORDS = {
    "main": "मैं", "mai": "मैं", "yaar": "यार", "yar": "यार",
    "nhi": "नहीं", "nahin": "नहीं", "kr": "कर", "krna": "करना", "krte": "करते",
    "pta": "पता", "bht": "बहुत", "bohot": "बहुत", "acha": "अच्छा", "accha": "अच्छा",
    "thik": "ठीक", "theek": "ठीक", "abhi": "अभी", "kyu": "क्यों", "kyun": "क्यों",
}

# Pronouns, postpositions, auxiliaries, the commonest verbs and adverbs.
GRAMMAR = frozenset((
    "है हैं था थी थे हो हूँ हूं होता होती होते होगा होगी होंगे हुआ हुई हुए का की के को से में पर ने "
    "तक और या तो भी ही नहीं नही ना मत क्या क्यों कैसे कैसा कैसी कब कहां कहाँ कौन कितना कितने कितनी "
    "किस किसी किसने कोई कुछ सब सभी मैं मैंने मुझे मुझको मेरा मेरी मेरे हम हमने हमें हमको हमारा हमारी "
    "हमारे तू तूने तुझे तेरा तेरी तेरे तुम तुमने तुम्हें तुम्हारा तुम्हारी तुम्हारे आप आपने आपको "
    "आपका आपकी आपके वह वो उस उसे उसने उसका उसकी उसके उन उन्हें उन्होंने उनका उनकी उनके यह ये इस इसे "
    "इसने इसका इसकी इसके इन इन्हें इनका इनकी इनके जो जिस जिसे जिसने जिसका जिसकी जिसके अपना अपनी अपने "
    "कर करो करना करने करता करती करते करके किया की किए करेंगे करेगा करेगी करूंगा करूंगी रहा रही रहे "
    "रहो गया गई गए जा जाओ जाना जाने जाता जाती जाते जाएगा जाएगी आ आओ आना आने आता आती आते आया आई आए "
    "आएगा आएगी दो देना दिया दी दिए देता देते लो लेना लिया ली लिए लेते बोल बोलो बोला बताओ बताना सकता "
    "सकती सकते चाहिए चाहता चाहती चल चलो चला चलते हुं अब अभी यहां यहाँ वहां वहाँ इधर उधर जब तब फिर "
    "लेकिन मगर क्योंकि इसलिए अगर बहुत ज्यादा कम ठीक अच्छा वाला वाली वाले साथ बाद पहले जैसे ऐसा ऐसे "
    "वैसे सिर्फ बस कल आज "
).split())
# Spellings of those that are everyday English, or a name, too: no proof.
NOT_PROOF = frozenset(
    "ab aru ate aura ayr bad bas bata bol bola bus dee dena di do en eye fir gae gai ham hi hian ho hum hun"
    " idhar in is isa ise ja jaba jana jane je jo k kam kama kara kaun kee kis kr lee lena li lie liye lo low"
    " magar main maine mary mat me mem men mere mn ne par para pr sab sat sath se tab tak taka tera teri the"
    " thee tha to tu tune un una us usa use vale vali veh vo wale wali wah wo ya ye".split())


def flag(roman, native, english):
    if native in GRAMMAR and roman not in NOT_PROOF:
        return "2"
    return "1" if roman in english else "0"


def aligned_sentences(path):
    """Yields [(native, roman), ...] per sentence."""
    sentence = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) != 2:
                continue
            if parts[0] == "</s>":
                yield sentence
                sentence = []
            else:
                sentence.append((parts[0], parts[1]))
    if sentence:
        yield sentence


def clean(token):
    return STRIP.sub("", token)


def test_keys(hi_dir):
    with open(f"{hi_dir}/romanized/hi.romanized.rejoined.test.roman.txt", encoding="utf-8") as f:
        return {" ".join(line.split()) for line in f}


def english_words(cmudict):
    words = set()
    with open(cmudict, encoding="latin-1") as f:
        for line in f:
            if line.startswith(";;;"):
                continue
            word = line.split(" ", 1)[0].split("(")[0].lower()
            if LATIN.match(word):
                words.add(word)
    return words


def build(hi_dir, cmudict, min_count):
    counts = collections.defaultdict(collections.Counter)
    with open(f"{hi_dir}/lexicons/hi.translit.sampled.train.tsv", encoding="utf-8") as f:
        for line in f:
            native, roman, n = line.rstrip("\n").split("\t")
            roman = roman.lower()
            if LATIN.match(roman):
                counts[roman][native] += int(n)
    held_out = test_keys(hi_dir)
    for sentence in aligned_sentences(f"{hi_dir}/romanized/hi.romanized.rejoined.aligned.tsv"):
        if " ".join(r for _, r in sentence) in held_out:
            continue
        for native, roman in sentence:
            native, roman = clean(native), clean(roman).lower()
            if native and LATIN.match(roman) and re.search(f"[{DEVA}]", native):
                counts[roman][native] += 1
    for roman, native in CHAT_WORDS.items():
        counts[roman] = collections.Counter({native: 1000})
    english = english_words(cmudict)
    rows = []
    for roman, natives in counts.items():
        native, n = natives.most_common(1)[0]
        if sum(natives.values()) < min_count or not native:
            continue
        rows.append((roman, native, flag(roman, native, english)))
    return sorted(rows)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("hi_dir")
    ap.add_argument("cmudict")
    ap.add_argument("out")
    ap.add_argument("--min-count", type=int, default=2)
    args = ap.parse_args()
    rows = build(args.hi_dir, args.cmudict, args.min_count)
    with open(args.out, "w", encoding="utf-8", newline="\n") as f:
        for row in rows:
            f.write("\t".join(row) + "\n")
    print(f"{len(rows)} words ({sum(r[2] == '1' for r in rows)} also English, {sum(r[2] == '2' for r in rows)} grammar)", file=sys.stderr)


if __name__ == "__main__":
    main()
