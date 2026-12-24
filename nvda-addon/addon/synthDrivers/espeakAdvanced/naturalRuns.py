# eSpeak NG Advanced for NVDA: which language each piece of text is in, by its script.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""Language runs, as Android's LanguageRuns. Pure text: no NVDA and no engine."""

import re
import unicodedata

# Script ranges (first, last, script); text in no listed script (digits,
# punctuation, spaces) stays with the run around it.
_SCRIPTS = (
	(0x0041, 0x024F, "Latn"), (0x0370, 0x03FF, "Grek"), (0x0400, 0x052F, "Cyrl"), (0x0530, 0x058F, "Armn"),
	(0x0590, 0x05FF, "Hebr"), (0x0600, 0x06FF, "Arab"), (0x0750, 0x077F, "Arab"), (0x0900, 0x097F, "Deva"),
	(0x0980, 0x09FF, "Beng"), (0x0A00, 0x0A7F, "Guru"), (0x0A80, 0x0AFF, "Gujr"), (0x0B00, 0x0B7F, "Orya"),
	(0x0B80, 0x0BFF, "Taml"), (0x0C00, 0x0C7F, "Telu"), (0x0C80, 0x0CFF, "Knda"), (0x0D00, 0x0D7F, "Mlym"),
	(0x0D80, 0x0DFF, "Sinh"), (0x0E00, 0x0E7F, "Thai"), (0x1000, 0x109F, "Mymr"), (0x10A0, 0x10FF, "Geor"),
	(0x1100, 0x11FF, "Hang"), (0x1200, 0x137F, "Ethi"), (0x1C90, 0x1CBF, "Geor"), (0x1E00, 0x1EFF, "Latn"),
	(0x3040, 0x30FF, "Jpan"), (0x4E00, 0x9FFF, "Hani"), (0xAC00, 0xD7AF, "Hang"), (0xFB50, 0xFDFF, "Arab"),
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
	"mn": "Cyrl", "tt": "Cyrl", "ba": "Cyrl", "cv": "Cyrl", "ab": "Cyrl", "el": "Grek", "hy": "Armn",
	"ka": "Geor", "am": "Ethi", "ti": "Ethi", "ko": "Hang", "zh": "Hani", "yue": "Hani", "hak": "Hani",
	"ja": "Jpan",
}
ALSO_WRITTEN_IN = {"ja": {"Hani"}, "ko": {"Hani"}, "sr": {"Latn"}}
# A script's language when it is not the speaking language's own (as eSpeak switches).
SCRIPT_LANGUAGE = {
	"Latn": "en", "Deva": "hi", "Beng": "bn", "Guru": "pa", "Gujr": "gu", "Orya": "or", "Taml": "ta",
	"Telu": "te", "Knda": "kn", "Mlym": "ml", "Sinh": "si", "Thai": "th", "Mymr": "my", "Arab": "ar",
	"Hebr": "he", "Cyrl": "ru", "Grek": "el", "Armn": "hy", "Geor": "ka", "Ethi": "am", "Hang": "ko",
	"Hani": "zh", "Jpan": "ja",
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
_SENTENCE_BOUNDARY_CHARS = frozenset(".?!\n\r\u0964\u0965\u061f\u06d4\u3002")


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


def script_runs(text, lang, sensitivity="words", script_choices=None, letters_only=False):
	"""[(language family, text)]: runs in another script than lang's get that script's language.

	Matches Android's LanguageRuns: optional script_choices overrides default script-to-language
	mapping, and sensitivity ('words', 'phrases', 'sentences') absorbs isolated short foreign runs
	into the surrounding base language (unless letters_only prevents the base voice from reading them).
	"""
	base = family(lang)
	own = LANGUAGE_SCRIPT.get(base, "Latn")
	extra = ALSO_WRITTEN_IN.get(base, ())
	script_map = dict(SCRIPT_LANGUAGE)
	if any(ord(ch) > 0x2FFF for ch in text):
		# Kanji beside kana are Japanese, Hanja beside Hangul Korean (LanguageRuns.hanLanguage)
		beside = {_script(ch) for ch in text}
		script_map["Hani"] = "ja" if "Jpan" in beside else "ko" if "Hang" in beside else "zh"
	if script_choices:
		for sk, lv in script_choices.items():
			if not lv:
				continue
			norm_sk = _ANDROID_SCRIPT_KEYS.get(sk, sk)
			script_map[norm_sk] = family(lv)
	runs = []
	for ch in text:
		s = _script(ch)
		run_lang = base if s is None or s == own or s in extra else script_map.get(s, base)
		if s is None and runs:
			run_lang = runs[-1][0]
		if runs and runs[-1][0] == run_lang:
			runs[-1][1].append(ch)
		else:
			runs.append((run_lang, [ch]))
	out = [(lang_, "".join(chars)) for lang_, chars in runs]
	if len(out) <= 1 or sensitivity not in ("phrases", "sentences"):
		return out
	filtered = []
	for r_lang, r_text in out:
		if r_lang == base:
			filtered.append((r_lang, r_text))
			continue
		keep = True
		if letters_only and any(
			_script(ch) is not None and _script(ch) != own and _script(ch) not in extra
			for ch in r_text if ch.isalpha()
		):
			keep = True
		elif sensitivity == "phrases":
			has_digit = any(ch.isdigit() for ch in r_text)
			has_alpha = any(ch.isascii() and ch.isalpha() for ch in r_text)
			if not (has_digit and has_alpha) and _count_words(r_text, 2) < 2:
				keep = False
		elif sensitivity == "sentences":
			if not any(ch in _SENTENCE_BOUNDARY_CHARS for ch in r_text) and _count_words(r_text, 3) < 3:
				keep = False
		filtered.append((r_lang if keep else base, r_text))
	merged = []
	for r_lang, r_text in filtered:
		if merged and merged[-1][0] == r_lang:
			merged[-1] = (r_lang, merged[-1][1] + r_text)
		else:
			merged.append((r_lang, r_text))
	return merged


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
