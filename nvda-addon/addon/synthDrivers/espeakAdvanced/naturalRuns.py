# eSpeak NG Advanced for NVDA: which language each piece of text is in, by its script.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""Language runs, as Android's LanguageRuns. Pure text: no NVDA and no engine."""

import re
import unicodedata

try:
	from .naturalLanguageData import ALSO_ENGLISH, LATIN, LETTERS, NOT_WRITTEN, WORDS
except ImportError:  # the tests load this file by itself
	from naturalLanguageData import ALSO_ENGLISH, LATIN, LETTERS, NOT_WRITTEN, WORDS

# Script ranges (first, last, script); text in no listed script (digits,
# punctuation, spaces) stays with the run around it.
_SCRIPTS = (
	(0x0041, 0x024F, "Latn"), (0x0370, 0x03FF, "Grek"), (0x0400, 0x052F, "Cyrl"), (0x0530, 0x058F, "Armn"),
	(0x0590, 0x05FF, "Hebr"), (0x0600, 0x06FF, "Arab"), (0x0750, 0x077F, "Arab"), (0x0900, 0x097F, "Deva"),
	(0x0980, 0x09FF, "Beng"), (0x0A00, 0x0A7F, "Guru"), (0x0A80, 0x0AFF, "Gujr"), (0x0B00, 0x0B7F, "Orya"),
	(0x0B80, 0x0BFF, "Taml"), (0x0C00, 0x0C7F, "Telu"), (0x0C80, 0x0CFF, "Knda"), (0x0D00, 0x0D7F, "Mlym"),
	(0x0D80, 0x0DFF, "Sinh"), (0x0E00, 0x0E7F, "Thai"), (0x1000, 0x109F, "Mymr"), (0x10A0, 0x10FF, "Geor"),
	(0x1100, 0x11FF, "Hang"), (0x1200, 0x137F, "Ethi"), (0x1C90, 0x1CBF, "Geor"), (0x1E00, 0x1EFF, "Latn"),
	(0x3040, 0x30FF, "Jpan"), (0x4E00, 0x9FFF, "Hani"), (0xAAE0, 0xAAFF, "Mtei"), (0xABC0, 0xABFF, "Mtei"), (0xAC00, 0xD7AF, "Hang"), (0xFB50, 0xFDFF, "Arab"),
	(0xFE70, 0xFEFF, "Arab"),
)
# The script each language is written in (Latin when not listed).
LANGUAGE_SCRIPT = {
	"hi": "Deva", "mr": "Deva", "ne": "Deva", "sa": "Deva", "bho": "Deva", "brx": "Deva", "doi": "Deva",
	"hne": "Deva", "kok": "Deva", "mag": "Deva", "mai": "Deva", "bn": "Beng", "as": "Beng", "bpy": "Beng",
	"mni": "Beng", "pa": "Guru", "gu": "Gujr", "or": "Orya", "ta": "Taml", "te": "Telu", "kn": "Knda",
	"ml": "Mlym", "si": "Sinh", "th": "Thai", "my": "Mymr", "shn": "Mymr", "ur": "Arab", "ar": "Arab",
	"fa": "Arab", "ps": "Arab", "sd": "Arab", "ckb": "Arab", "ug": "Arab", "he": "Hebr", "ru": "Cyrl",
	"uk": "Cyrl", "be": "Cyrl", "bg": "Cyrl", "mk": "Cyrl", "sr": "Cyrl", "kk": "Cyrl", "ky": "Cyrl",
	"mn": "Cyrl", "tt": "Cyrl", "ba": "Cyrl", "cv": "Cyrl", "tg": "Cyrl", "ab": "Cyrl", "el": "Grek", "hy": "Armn",
	"ka": "Geor", "am": "Ethi", "ti": "Ethi", "ko": "Hang", "zh": "Hani", "yue": "Hani", "hak": "Hani",
	"ja": "Jpan",
}
ALSO_WRITTEN_IN = {"mni": {"Mtei"}, "ja": {"Hani"}, "ko": {"Hani"}, "sr": {"Latn"}}
# A script's language when it is not the speaking language's own (as eSpeak switches).
SCRIPT_LANGUAGE = {
	"Latn": "en", "Deva": "hi", "Beng": "bn", "Guru": "pa", "Gujr": "gu", "Orya": "or", "Taml": "ta",
	"Telu": "te", "Knda": "kn", "Mlym": "ml", "Sinh": "si", "Thai": "th", "Mymr": "my", "Arab": "ar",
	"Hebr": "he", "Cyrl": "ru", "Grek": "el", "Armn": "hy", "Geor": "ka", "Ethi": "am", "Hang": "ko",
	"Hani": "zh", "Jpan": "ja", "Mtei": "mni",
}
_FAMILY_ALIASES = {"nb": "no", "nn": "no", "cmn": "zh", "in": "id", "iw": "he", "fil": "tl"}


def _script(ch):
	cp = ord(ch)
	if cp < 0x41:
		return None
	for first, last, script in _SCRIPTS:
		if first <= cp <= last:
			return script if ch.isalpha() or unicodedata.category(ch).startswith("M") else None
	return None


def family(lang):
	code = (lang or "").lower().replace("-", "_").split("_")[0]
	return _FAMILY_ALIASES.get(code, code)


_ANDROID_SCRIPT_KEYS = {
	"latin": "Latn", "hi": "Deva", "bn": "Beng", "ar": "Arab", "cyr": "Cyrl", "he": "Hebr",
	"el": "Grek", "te": "Telu", "or": "Orya", "zh": "Hani", "ja": "Jpan", "eth": "Ethi",
}
_SENTENCE_BOUNDARY_CHARS = frozenset(".?!\n\r\u0964\u0965\uabeb\u061f\u06d4\u3002")


def _count_words(text, max_count):
	words, in_word = 0, False
	for ch in text:
		is_word = ch.isalnum() or unicodedata.category(ch).startswith("M") or ch in ("\u200c", "\u200d")
		if is_word:
			if not in_word:
				words += 1
				if words >= max_count:
					return words
				in_word = True
		else:
			in_word = False
	return words


# Links and email addresses (SpeechLinks): one piece, read as Latin text.
_LINKS = re.compile(
	r"(?i)(?<![\w@./-])(?:https?://|www\.)[^\s<>\"'\u00ab\u00bb\u201c\u201d\u2018\u2019]+"
	r"|(?<![\w@./-])[\w.%+-]+@[\w.-]+\.[a-z]{2,}\b")
_OPENING = frozenset("\"'\u00a1\u00bf\u00ab\u2039@#")
_SENTENCE = re.compile(r".*?(?:\n|[.?!\u06d4\u061f\u0964\u0965\uabeb\u0589](?=\s|$)|$)\s*", re.S)
_WORD = re.compile(r"[^\W\d_]+")
_WORD_AND_MARKS = re.compile(r"[^\W\d_](?:[^\W\d_]|[\u0300-\u036f\u0610-\u061a\u064b-\u065f\u0670])*")


def _is_opening(ch):
	return ch in _OPENING or unicodedata.category(ch) in ("Ps", "Pi")


def _is_digit(ch):
	return "0" <= ch <= "9"


def _cut(text, start, at, language):
	"""Where a run in language that has its first letter at `at` begins: its number, spaces and opening marks go with it."""
	cut = at
	before = text[cut - 1]
	if LANGUAGE_SCRIPT.get(language, "Latn") == "Latn" and (
			_is_digit(before) or before == "%" or before == "-" and cut - 1 > start and _is_digit(text[cut - 2])):
		# "10:30am", "4G", "$50k": the number is part of the word.
		probe = cut
		while probe > start and (_is_digit(text[probe - 1]) or (
				text[probe - 1] in ":.,-%" and probe - 1 > start and _is_digit(text[probe - 2]))):
			probe -= 1
		if probe > start and unicodedata.category(text[probe - 1]) == "Sc":
			probe -= 1
		if probe < cut and (probe == start or text[probe - 1].isspace() or _is_opening(text[probe - 1])):
			cut = probe
	while cut > start and (text[cut - 1].isspace() or _is_opening(text[cut - 1]) and (
			cut - 1 == start or text[cut - 2].isspace())):
		cut -= 1
	return at if cut == start else cut


def _split(text, base, own, script_map):
	"""[(language, text)] by script alone."""
	extra = ALSO_WRITTEN_IN.get(base, ())
	latin = base if own == "Latn" or "Latn" in extra else script_map.get("Latn", base)
	links = [m.span() for m in _LINKS.finditer(text)] if "." in text else []
	out, start, current = [], 0, None
	for i, ch in enumerate(text):
		if any(a <= i < b for a, b in links):
			language = latin
		else:
			script = _script(ch)
			if script is None:
				continue
			language = base if script == own or script in extra else script_map.get(script, base)
		if current is None:
			current = language
		elif language != current:
			cut = _cut(text, start, i, language)
			out.append((current, text[start:cut]))
			start, current = cut, language
	out.append((current or base, text[start:]))
	return out


def _writes(language, text):
	"""False if text has a letter language never writes."""
	if language == "ckb" and any(w[0] == "\u0627" for w in _WORD_AND_MARKS.findall(text)):
		return False  # Sorani never starts a word with a bare alef
	never = NOT_WRITTEN.get(language, "")
	return not any(ch in never for ch in text.lower())


def _by_letters(script, own, text):
	"""(language, how many of its letters, only shared letters) or (None, 0, False); own wins a tie."""
	low = text.lower()
	for weak in (False, True):
		best, most = None, 0
		for shared, language, letters in LETTERS[script]:
			if shared == weak:
				n = sum(ch in letters for ch in low)
				if n and (n > most or n == most and language == own) and _writes(language, text):
					best, most = language, n
		if best:
			return best, most, weak
	return None, 0, False


def _by_words(script, language, text):
	if script == "Cyrl" and language not in ("ru", "uk"):
		return None
	words = _WORD_AND_MARKS.findall(text.lower())
	scores = sorted(((sum(w in known for w in words), code) for code, known in WORDS.items()
		if LANGUAGE_SCRIPT.get(code) == script), reverse=True)
	lead = scores and scores[0][0] > (scores[1][0] if len(scores) > 1 else 0)
	return scores[0][1] if lead and _writes(scores[0][1], text) else None


def _by_sentence(script, language, text):
	"""(the sentence's language, whether the sentence itself says so) (LanguageRuns.bySentence)."""
	found, count, weak = _by_letters(script, language, text)
	if found == language:
		return language, True
	if found is None or weak:
		by_words = _by_words(script, language, text)
		if by_words:
			return by_words, True
	if found and not weak:
		return found, True
	usual = SCRIPT_LANGUAGE[script]
	if language in NOT_WRITTEN:
		return (language if _writes(language, text) else found or usual), found is not None
	if found is None or language != usual and not (found == "ar" and count >= 2):
		return language, found is not None
	return found, True


_ONLY_ENGLISH = LATIN["en"].difference(*ALSO_ENGLISH.values())


def latin_language(text, speaking):
	"""The language of Latin text that is clearly another than the one speaking, or None (LatinLanguageDetector)."""
	if len(text) < 8:
		return None
	words = _WORD.findall(text.lower())
	from_english = speaking not in ALSO_ENGLISH
	shared = ALSO_ENGLISH.get(speaking, ())
	scores = {code: sum(w in known and not (code == "en" and w in shared) for w in words)
		for code, known in LATIN.items()}
	if not from_english and not any(w in _ONLY_ENGLISH for w in words):
		scores["en"] = 0  # "was", "in" and "an" are German too
	own = scores["en" if from_english else speaking]
	others = sorted(((n, code) for code, n in scores.items()
		if code != speaking and not (from_english and code == "en")), reverse=True)
	best, code = others[0]
	return code if best >= 2 and best > others[1][0] and best * 4 >= len(words) and best > 2 * own else None


def _identify(runs, base, chosen, detect_latin):
	"""Tell languages of one script apart, sentence by sentence (LanguageRuns.identify)."""
	pieces = []  # [language, text, the script judged or None, whether the sentence says its language]
	for language, run in runs:
		script = LANGUAGE_SCRIPT.get(language, "Latn")
		known = script in LETTERS and (
			language == SCRIPT_LANGUAGE[script] or any(code == language for _w, code, _l in LETTERS[script]))
		if script in chosen or not (known or script == "Latn" and detect_latin and language in LATIN):
			pieces.append([language, run, None, False])
			continue
		previous = None
		for sentence in filter(None, _SENTENCE.findall(run)):
			if previous and not any(ch.isalpha() for ch in sentence):
				found, sure = previous, False
			elif known:
				found, sure = _by_sentence(script, language, sentence)
			else:
				found = latin_language(sentence, language)
				sure = found is not None or any(w in LATIN[language] for w in _WORD.findall(sentence.lower()))
				found = found or language
			previous = found
			pieces.append([found, sentence, script, sure])
	_settle(pieces, base)
	return [(language, run) for language, run, _script_, _sure in pieces]


def _settle(pieces, base):
	"""A sentence nothing decides follows the decided ones around it (LanguageRuns.settle)."""
	settled = []
	for i, (label, text, script, sure) in enumerate(pieces):
		settled.append(label)
		if script is None or sure or not any(ch.isalpha() for ch in text):
			continue
		same = [(k, p[0]) for k, p in enumerate(pieces) if p[2] == script and p[3]]
		before = next((code for k, code in reversed(same) if k < i), None)
		after = next((code for k, code in same if k > i), None)
		better = None
		if before and after:
			if before == after or label not in (before, after):
				better = before
		elif script != "Latn" and label != base and (before or after):
			near = before or after
			if 2 * sum(code == near for _k, code in same) > len(same):
				better = near
		if better and _writes(better, text):
			settled[i] = better
	for i, piece in enumerate(pieces):
		if i and piece[2] and piece[2] == pieces[i - 1][2] and not any(ch.isalpha() for ch in piece[1]):
			settled[i] = settled[i - 1]
		piece[0] = settled[i]


def _joined(runs):
	out = []
	for language, text in runs:
		if out and out[-1][0] == language:
			out[-1] = (language, out[-1][1] + text)
		else:
			out.append((language, text))
	return out


def script_runs(text, lang, sensitivity="words", script_choices=None, letters_only=False, detect_latin=False):
	"""[(language family, text)]: runs in another language than lang's get that language.

	As Android's LanguageRuns: by script, then sentence by sentence where languages share one.
	script_choices overrides a script's language, detect_latin (off by default) also tells European
	languages apart, and sensitivity ('words', 'phrases', 'sentences') leaves short foreign runs with
	the text around them (unless letters_only: that voice cannot read them).
	"""
	base = family(lang)
	own = LANGUAGE_SCRIPT.get(base, "Latn")
	extra = ALSO_WRITTEN_IN.get(base, ())
	script_map = dict(SCRIPT_LANGUAGE)
	if any(ord(ch) > 0x2FFF for ch in text):
		# Kanji beside kana are Japanese, Hanja beside Hangul Korean (LanguageRuns.hanLanguage)
		beside = {_script(ch) for ch in text}
		script_map["Hani"] = "ja" if "Jpan" in beside else "ko" if "Hang" in beside else "zh"
	chosen = {_ANDROID_SCRIPT_KEYS.get(sk, sk): family(lv) for sk, lv in (script_choices or {}).items() if lv}
	script_map.update(chosen)
	out = _joined(_identify(_split(text, base, own, script_map), base, chosen, detect_latin))
	if len(out) <= 1 or sensitivity not in ("phrases", "sentences"):
		return out
	filtered = []
	for r_lang, r_text in out:
		keep = True
		if r_lang == base or letters_only and any(
				_script(ch) not in (None, own) and _script(ch) not in extra for ch in r_text if ch.isalpha()):
			pass
		elif sensitivity == "phrases":
			compound = any(ch.isdigit() for ch in r_text) and any(ch.isascii() and ch.isalpha() for ch in r_text)
			keep = compound or _count_words(r_text, 2) >= 2
		else:
			keep = any(ch in _SENTENCE_BOUNDARY_CHARS for ch in r_text) or _count_words(r_text, 3) >= 3
		filtered.append((r_lang if keep else base, r_text))
	return _joined(filtered)


_DIGITS = re.compile(r"\d+(?:[.,:]\d+)*")


def digit_runs(text):
	"""[(is digits, text)]: letter voices say no digits, so eSpeak reads them."""
	out, at = [], 0
	for m in _DIGITS.finditer(text):
		if m.start() > at:
			out.append((False, text[at: m.start()]))
		out.append((True, m.group()))
		at = m.end()
	if at < len(text):
		out.append((False, text[at:]))
	return out
