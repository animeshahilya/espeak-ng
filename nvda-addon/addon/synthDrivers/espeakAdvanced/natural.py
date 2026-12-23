# eSpeak NG Advanced for NVDA: natural voices.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""Natural voices: text -> model inputs -> audio, for every voice kind the
Android app offers (Piper and SYSPIN/Rasa letter voices, Kitten, tiny-voca,
Pocket). A port of the Android app's piper package, kept to what a screen
reader needs.

The heavy parts live in the engine DLL (natural.c): ONNX Runtime, eSpeak's
phonemizer and libsonic. Here only ids are built and a few small tensors read;
audio stays in native memory until it reaches the player as 16-bit PCM.
No NVDA imports, so it runs from a plain 64-bit Python too (tests).
"""

import contextlib
import ctypes
import glob
import hashlib
import json
import math
import os
import random
import re
import struct
import threading
import time
import unicodedata
import zlib
from collections import OrderedDict
from concurrent.futures import ThreadPoolExecutor
from ctypes import POINTER, byref, c_char_p, c_float, c_int, c_int64, c_longlong, c_short, c_void_p, c_wchar_p

try:
	from . import naturalSplit, naturalText
except ImportError:
	import naturalSplit
	import naturalText

phrase_pauses = naturalText.phrase_pauses
separate_indic_sentences = naturalText.separate_indic_sentences
hinglish_process = naturalText.HinglishReader.process

FLOAT, INT64 = 1, 7
_ERR = 512
RECORD_SEP, FIELD_SEP = "\x1e", "\x1f"


class NaturalError(Exception):
	pass


class Stopped(Exception):
	pass


def _bind(dll):
	sig = {
		"nv_ort_load": (c_int, [c_wchar_p, c_char_p, c_int]),
		"nv_open": (c_void_p, [c_wchar_p, c_int, c_wchar_p, c_int, c_char_p, c_int]),
		"nv_close": (None, [c_void_p]),
		"nv_io_name": (c_int, [c_void_p, c_int, c_int, c_char_p, c_int]),
		"nv_tensor": (c_void_p, [c_int, POINTER(c_int64), c_int, c_void_p, c_char_p, c_int]),
		"nv_tensor_data": (c_longlong, [c_void_p, POINTER(c_int64), POINTER(c_int), POINTER(c_int), POINTER(c_void_p)]),
		"nv_release": (None, [c_void_p]),
		"nv_run": (c_int, [c_void_p, c_int, POINTER(c_char_p), POINTER(c_void_p), c_int, POINTER(c_char_p),
			POINTER(c_void_p), c_char_p, c_int]),
		"nv_stop": (None, []),
		"nv_phonemize": (c_void_p, [c_char_p, c_char_p, c_int]),
		"nv_free": (None, [c_void_p]),
		"nv_level": (None, [c_void_p, c_int, POINTER(c_float), POINTER(c_float)]),
		"nv_trim": (None, [c_void_p, c_int, c_float, c_int, POINTER(c_int), POINTER(c_int)]),
		"nv_sonic_open": (c_void_p, [c_int, c_float, c_float, c_float, c_float]),
		"nv_sonic_process": (c_int, [c_void_p, c_void_p, c_int, c_int, c_void_p, c_int]),
		"nv_sonic_close": (None, [c_void_p]),
		"nv_sonic_volume": (None, [c_void_p, c_float]),
		"nv_treble_cut": (None, [c_void_p, c_int, c_int]),
	}
	for name, (res, args) in sig.items():
		f = getattr(dll, name)
		f.restype, f.argtypes = res, args
	optional = {
		"nv_speaking": (None, [c_int]),
		"barq_open": (c_void_p, [c_char_p]),
		"barq_mark": (c_void_p, [c_void_p, c_char_p, ctypes.c_size_t, POINTER(ctypes.c_size_t)]),
		"barq_free": (None, [c_void_p]),
		"barq_close": (None, [c_void_p]),
		"nv_trim_speech": (None, [c_void_p, c_int, c_int, c_int, POINTER(c_int), POINTER(c_int)]),
		"nv_cut_pauses": (c_int, [c_void_p, c_int, c_int, c_int]),
		"nv_set_script_language": (c_int, [c_char_p, c_char_p]),
		"nv_audio_opt_open": (c_void_p, [c_int, c_int, c_int, c_int]),
		"nv_audio_opt_reset": (None, [c_void_p, c_int, c_int]),
		"nv_audio_opt_process": (None, [c_void_p, c_void_p, c_int]),
		"nv_audio_opt_finish": (c_int, [c_void_p, c_void_p, c_int]),
		"nv_audio_opt_close": (None, [c_void_p]),
	}
	for name, (res, args) in optional.items():
		f = getattr(dll, name, None)
		if f is not None:
			f.restype, f.argtypes = res, args
	return dll


# Tensors and sessions


class Tensor:
	"""An ONNX Runtime value owned by Python (released with the object)."""

	def __init__(self, nv, handle):
		self.nv, self.handle = nv, handle

	@classmethod
	def make(cls, nv, type, values, shape):
		count = 1
		for d in shape:
			count *= d
		if isinstance(values, (bytes, bytearray)):
			data = ctypes.create_string_buffer(bytes(values), len(values))
		elif isinstance(values, ctypes.Array):
			data = values
		else:
			data = ((c_float if type == FLOAT else c_int64) * count)(*values) if count else None
		err = ctypes.create_string_buffer(_ERR)
		handle = nv.nv_tensor(type, (c_int64 * len(shape))(*shape), len(shape),
			ctypes.addressof(data) if data is not None else None, err, _ERR)
		if not handle:
			raise NaturalError(err.value.decode("utf-8", "replace"))
		return cls(nv, handle)

	def info(self):
		shape, rank, type, data = (c_int64 * 8)(), c_int(), c_int(), c_void_p()
		count = self.nv.nv_tensor_data(self.handle, shape, byref(rank), byref(type), byref(data))
		if count < 0 or rank.value < 0 or rank.value > 8:
			raise NaturalError("ONNX Runtime returned an unreadable tensor")
		return list(shape[: rank.value]), type.value, data.value or 0, count

	def floats(self):
		_shape, type, ptr, count = self.info()
		if count and not ptr:
			raise NaturalError("ONNX Runtime returned a tensor with no data")
		if type == INT64:
			return [float(x) for x in (c_int64 * count).from_address(ptr)] if count else []
		return list((c_float * count).from_address(ptr)) if count else []

	def __del__(self):
		if self.handle:
			self.nv.nv_release(self.handle)
			self.handle = None


class Session:
	def __init__(self, nv, model, threads, optimized=None, fold=False):
		self.nv = nv
		self.handle = None
		err = ctypes.create_string_buffer(_ERR)
		self.handle = nv.nv_open(model, threads, optimized, int(fold), err, _ERR)
		if not self.handle:
			raise NaturalError(err.value.decode("utf-8", "replace"))
		try:
			self.inputs = self._names(0)
			self.outputs = self._names(1)
		except BaseException:
			self.close()
			raise

	def __del__(self):
		try:
			self.close()
		except Exception:
			pass

	def _names(self, output):
		buf = ctypes.create_string_buffer(256)
		n = self.nv.nv_io_name(self.handle, output, -1, None, 0)
		names = []
		for i in range(n):
			self.nv.nv_io_name(self.handle, output, i, buf, 256)
			names.append(buf.value.decode())
		return names

	def run(self, feeds, outputs=None):
		"""feeds: name -> Tensor. Returns {name: Tensor}."""
		outputs = outputs or self.outputs
		names = list(feeds)
		in_names = (c_char_p * len(names))(*[n.encode() for n in names])
		in_values = (c_void_p * len(names))(*[feeds[n].handle for n in names])
		out_names = (c_char_p * len(outputs))(*[n.encode() for n in outputs])
		out_values = (c_void_p * len(outputs))()
		err = ctypes.create_string_buffer(_ERR)
		res = self.nv.nv_run(self.handle, len(names), in_names, in_values, len(outputs), out_names, out_values, err, _ERR)
		got = {n: Tensor(self.nv, v) for n, v in zip(outputs, out_values) if v}
		if res == 1:
			raise Stopped()
		if res != 0:
			raise NaturalError(err.value.decode("utf-8", "replace"))
		return got

	def close(self):
		if self.handle:
			self.nv.nv_close(self.handle)
			self.handle = None


# Voice configs


_MARK = "̀-ͯ᷀-᷿⃐-⃿"
_END = rf"(?![^\W\d_]|[{_MARK}ː])"
_FLAP = ["ɽʱ", "r.h", "ɽ", "r.", "ʱ", "ʰ"]
_CA_OTHER = r"[^\s" + _MARK + "aeiouɛɔəɐ]"
# Java's (?<!ˈ[...]{0,3}): Python needs one fixed-width look-behind per width.
_CA_NOT_STRESSED = "".join("(?<!ˈ" + _CA_OTHER * n + ")" for n in range(4))
# Fork-only spellings put back the way each voice was trained (PiperPhonemes.SPELLINGS).
_SPELLINGS = {
	"hi": _FLAP + ["æ", "ɛ"],
	"ur": _FLAP + ["ɾ", "r", "ɑ", "a", "ɳ", "n", "ŋ", "n"],
	"ml": ["ɻ", "r."] + _FLAP,
	"ne": ["ɽʱ", "ɖʰ", "ɽ", "ɖ", "dzʱ", "ɟʰ", "dz", "ɟ", "tsʰ", "cʰ", "ts", "c", "ʱ", "ʰ"],
	"kn": _FLAP + ["ɾ", "ɹ"],
	"te": ["ŋ", "n", "ɲ", "n"],
	"ar": ["ðˤ", "ð"],
	"sv:old": ["ɧ", "sx", "ɳ", "rn", "ɭ", "rl", "ɖ", "rd", "ʈ", "t"],
	"uk:old": ["w(?=[ptkfsʃxʧ])", "f", "[ʋw]", "β", "ʲ", "j"],
	"ca:old": ["ʃ", "ɕ", "ʒ", "ʑ", "ɱ", "n", "ə" + _END, "ɐ", _CA_NOT_STRESSED + "u", "ʊ",
		"i(?=[ˈˌ]?[aeoɔɛɐə])", "j"],
	"de:old": ["ʏ", "y", "ʊɐ", "??"],
}
for _lang in ("pa", "gu", "mr", "or", "as", "sd", "bn", "ta", "si", "kok", "bpy"):
	_SPELLINGS[_lang] = _FLAP
# Plain-text spellings are literal; the others are regular expressions.
_REGEX = {"uk:old", "ca:old"}


def _spellings(voice, old):
	if not voice:
		return []
	voice = voice.lower()
	pairs = (old and _SPELLINGS.get(voice + ":old")) or _SPELLINGS.get(voice) or _SPELLINGS.get(voice.split("-")[0]) or []
	key = voice + ":old" if old and voice + ":old" in _SPELLINGS else voice
	return [(re.compile(p if key in _REGEX else re.escape(p)), r) for p, r in zip(pairs[::2], pairs[1::2])]


# Voices with their own reading fixes (PiperVoiceConfig on Android).
_HISSY = {
	"gu_IN-hetal-medium", "gu_IN-hetal-compact",
	"en_IN-priya-medium", "en_IN-priya-compact",
	"en_US-ljspeech-high", "en_US-ljspeech-compact",
	"kn_IN-spoorthi-medium",
}
_FINAL_STOP = {"el_GR-rapunzelina-medium", "en_US-hfc_female-medium", "en_US-amy-medium", "en_IN-rahul-medium", "en_IN-rahul-compact"}
_SHORT_CHUNKS = {"en_IN-rahul-medium", "en_IN-rahul-compact"}
_NORMAL_SPEED_SHORT_INPUT = {"en_IN-rahul-medium", "en_IN-rahul-compact"}
_TASHKEEL = frozenset({"ar_JO-kareem-medium", "ar_JO-clartts-medium"})
_DEFAULT_SPEAKER = {
	"af_ZA-google-medium": 7,
	"ku_TR-berfin_renas-medium": 1,
	"si_LK-google-medium": 1,
}
_TINY_VOCA_FALLBACK = {"r": "ɹ", "x": "k", "ç": "k", "ɬ": "l", "ʲ": "j", "ɑ": "ɑː", "e": "eɪ", "u": "uː"}
_LEAD_IN = 8


class Config:
	def __init__(self, key, path):
		with open(path, encoding="utf-8") as f:
			c = json.load(f)
		self.key = key
		self.kind = c.get("phoneme_type", "espeak")
		audio = c.get("audio") or {}
		self.sample_rate = audio.get("sample_rate", 22050)
		self.hop_length = audio.get("hop_length", 256)
		self.espeak_voice = (c.get("espeak") or {}).get("voice")
		self.family = (c.get("language") or {}).get("family", "")
		inf = c.get("inference") or {}
		self.noise_scale = inf.get("noise_scale", 0.667)
		self.length_scale = inf.get("length_scale", 1.0)
		self.noise_w = inf.get("noise_w", 0.8)
		self.num_speakers = c.get("num_speakers", 1)
		raw_spk = c.get("default_speaker_id") or 0
		self.speaker = raw_spk if raw_spk != 0 else _DEFAULT_SPEAKER.get(key, 0)
		self.default_speaker = self.speaker
		# Speaker names of multi-speaker voices, by id (the panel's speaker choice).
		self.speaker_names = {v: k for k, v in (c.get("speaker_id_map") or {}).items() if isinstance(v, int)}
		self.ids = {k: v for k, v in (c.get("phoneme_id_map") or {}).items()}
		self.clusters = sorted((c.get("vowel_clusters") or []), key=len, reverse=True)
		m = re.match(r"^(\d+)\.(\d+)", c.get("piper_version", ""))
		old = not m or (int(m.group(1)), int(m.group(2))) < (1, 3)
		self.spellings = _spellings(self.espeak_voice, old) if self.kind == "espeak" else []
		extra = c.get("kitten") or c.get("tiny_voca") or c.get("paradee") or {}
		self.replace = sorted((extra.get("replace") or {}).items(), key=lambda kv: -len(kv[0]))
		# A letter voice's text_fold: letters typed from another keyboard (Sorani ك ي ة)
		self.text_fold = str.maketrans(c.get("text_fold") or {})
		self.lead_in = c.get("lead_in", True)  # "lead_in": false - Sorani Vekol says lone words better without it
		tv = c.get("tiny_voca") or {}
		self.stress = tv.get("stress", True)
		self.tones = tv.get("tones")  # tone languages (TinyTonal.java)
		self.pitch_offset = float(tv.get("pitch_offset", 0.0))  # Tiny Vanya's per-token pitch
		self.dictionary = "japanese.dic" if "japanese.dic" in (tv.get("files") or {}) else None  # reads kanji (japanese.c)
		self.indic = tv.get("indic")  # RL10x Indic model's front end (TinyIndic.java)
		# As TinyVoca.java: a config's own list, even empty, replaces English's
		self.fallback = tv["fallback"] if isinstance(tv.get("fallback"), dict) else _TINY_VOCA_FALLBACK
		self.hissy = key in _HISSY
		self.final_stop = key in _FINAL_STOP
		self.short_chunks = key in _SHORT_CHUNKS
		self.normal_speed_short_input = key in _NORMAL_SPEED_SHORT_INPUT
		self.tashkeel = key in _TASHKEEL

	@property
	def reads_letters(self):
		"""SYSPIN/Rasa/Rahul read script letters, not phonemes (and say no digits)."""
		return self.kind == "text"


# Chunks of text: (text or IPA, ends a sentence)

_ABBREVIATIONS = frozenset({
	"mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "inc", "ltd", "co", "corp",
	"ave", "blvd", "no", "rs", "fig", "vol", "approx", "dept", "govt", "mt",
})
_CLOSERS = "\"')]}»”’」』"
_CLAUSE_MARKS = ",;:–—،、，"
_HARD_SENTENCE_MARKS = "\n।॥。！？؟"
_SOFT_SENTENCE_MARKS = ".!?…"


_ABBREV_TITLES = frozenset({"mr", "mrs", "ms", "dr", "prof", "sr", "jr"})


def _next_word_is_lower_or_initial(text, dot):
	"""The word after the dot: lowercase/digit continuation, or another
	initial (a single capital followed by its own dot)."""
	j = dot + 1
	while j < len(text) and text[j].isspace():
		j += 1
	if j >= len(text):
		return True
	if text[j].islower() or text[j].isdigit():
		return True
	if text[j].isupper():
		k = j + 1
		while k < len(text) and text[k].isalpha():
			k += 1
		return k - j == 1 and k < len(text) and text[k] == "."
	return False


def _is_abbrev_before(text, sent_start, dot):
	w = dot
	while w > sent_start and (text[w - 1].isalnum() or text[w - 1] == "."):
		w -= 1
	word = text[w:dot]
	if not word:
		return False
	lower = word.lower()
	if lower in _ABBREV_TITLES:
		return True
	if lower in _ABBREVIATIONS:
		# "Acme Inc. He likes it." is a sentence end; "Rs. 3.5 million" and
		# "U.S. dollars" continue. Only continuation suppresses the split.
		return _next_word_is_lower_or_initial(text, dot)
	if all(len(part) == 1 and part.isalpha() for part in word.split(".")):
		# An initial suppresses the split only when the text continues with
		# a lowercase word or the next initial, or follows an initial itself
		# ("J. R. Smith"), not at a capitalised sentence start ("Option A.
		# Next option").
		return (_next_word_is_lower_or_initial(text, dot)
			or re.search(r"(?:^|\s)[^\W\d_]\.\s+$", text[sent_start:w]) is not None)
	return False


def text_sentences(text):
	out, start, i, n = [], 0, 0, len(text)
	while i < n:
		ch = text[i]
		end = ch in _HARD_SENTENCE_MARKS
		if not end and ch in _SOFT_SENTENCE_MARKS:
			nxt = text[i + 1] if i + 1 < n else " "
			end = (nxt.isspace() or nxt in _CLOSERS) and not (ch == "." and _is_abbrev_before(text, start, i))
		if end:
			j = i + 1
			while j < n and text[j] in _CLOSERS:
				j += 1
			s = text[start:j].strip()
			if s:
				out.append(s)
			start = j
			while start < n and text[start].isspace():
				start += 1
			i = j
			continue
		i += 1
	tail = text[start:].strip()
	if tail:
		out.append(tail)
	return out


def _word_cut(text, start, target, end):
	for d in range(end - start):
		for pos in (target - d, target + d):
			if start < pos < end and text[pos].isspace():
				return pos
	# No whitespace anywhere in range (a spaceless run): cut hard at the
	# target instead of returning the whole rest as one oversized piece.
	return min(end, max(start + 1, target))


def _clause_spans(text):
	spans, start = [], 0
	for i, ch in enumerate(text):
		if ch in _CLAUSE_MARKS and i + 1 < len(text) and text[i + 1].isspace():
			spans.append((start, i + 1))
			start = i + 1
			while start < len(text) and text[start].isspace():
				start += 1
	if start < len(text):
		spans.append((start, len(text)))
	return spans


def _split_sentence_budget(text, budget):
	if len(text) <= budget:
		return [text]
	pieces, cur_start, cur_end = [], -1, -1
	for s, e in _clause_spans(text):
		if e - s > budget:
			if cur_start >= 0:
				pieces.append(text[cur_start:cur_end].strip())
				cur_start = -1
			parts = (e - s + budget - 1) // budget
			at = s
			for p in range(1, parts):
				cut = _word_cut(text, at, s + (e - s) * p // parts, e)
				part = text[at:cut].strip()
				if part:
					pieces.append(part)
				at = cut
				while at < e and text[at].isspace():
					at += 1
			tail = text[at:e].strip()
			if tail:
				pieces.append(tail)
		elif cur_start >= 0 and e - cur_start > budget:
			pieces.append(text[cur_start:cur_end].strip())
			cur_start, cur_end = s, e
		else:
			if cur_start < 0:
				cur_start = s
			cur_end = e
	if cur_start >= 0:
		pieces.append(text[cur_start:cur_end].strip())
	return [p for p in pieces if p]


def sentence_chunks(text, model_speed=1.0):
	"""Whole sentences and clause-bounded pieces for text-in voices (Android SentenceChunks)."""
	grow = max(0.5, model_speed)
	first = min(130, round(60 * grow))
	later = min(270, round(160 * grow))
	out, cur = [], []
	for s in text_sentences(text):
		cur_len = sum(len(x) for x in cur) + max(0, len(cur) - 1)
		budget = first if not out else later
		if cur and cur_len + 1 + len(s) <= budget:
			cur.append(s)
			continue
		if not out and not cur and len(s) > first:
			end = 0
			for _cs, ce in _clause_spans(s):
				if ce > first:
					break
				end = ce
			head_end = end if end > 0 else _word_cut(s, 0, first, len(s))
			head = s[:head_end].strip()
			if head:
				comma = head[-1] in (_CLAUSE_MARKS + _SOFT_SENTENCE_MARKS + _HARD_SENTENCE_MARKS + _CLOSERS)
				out.append((head if head_end == len(s) or comma else head + ",", head_end == len(s)))
			rest = s[head_end:].strip()
			if rest:
				pieces = _split_sentence_budget(rest, later)
				for p in pieces[:-1]:
					comma = p[-1] in (_CLAUSE_MARKS + _SOFT_SENTENCE_MARKS + _HARD_SENTENCE_MARKS + _CLOSERS)
					out.append((p if comma else p + ",", False))
				cur = [pieces[-1]]
			continue
		if cur:
			out.append((" ".join(cur), True))
		pieces = _split_sentence_budget(s, later if out else first)
		if len(pieces) == 1:
			cur = [pieces[0]]
		else:
			for p in pieces[:-1]:
				comma = p[-1] in (_CLAUSE_MARKS + _SOFT_SENTENCE_MARKS + _HARD_SENTENCE_MARKS + _CLOSERS)
				out.append((p if comma else p + ",", False))
			cur = [pieces[-1]]
	if cur:
		out.append((" ".join(cur), True))
	return out


# A stop with the length mark (Telugu/Tamil since upstream PRs 2834/2823).
_LONG_STOP = re.compile("([kgcɟʈɖtdpb])([ʰʱ]?)ː")


def doubled_stops(voice, raw):
	"""Telugu/Tamil long stops ("kː") spelled doubled again, as every natural voice of theirs was trained (PiperPhonemes.doubledStops)."""
	if not raw or not voice or "ː" not in raw or voice.lower().split("-")[0] not in ("te", "ta"):
		return raw
	return _LONG_STOP.sub(r"\1\1\2", raw)


def _phonemize_word_fn(nv, voice):
	def word_ipa(w):
		if not w:
			return ""
		ptr = nv.nv_phonemize((voice or "lt").encode(), w.encode("utf-8", "ignore"), 0)
		if not ptr:
			return ""
		try:
			raw = ctypes.string_at(ptr).decode("utf-8", "replace")
		finally:
			nv.nv_free(ptr)
		parts = []
		for rec in raw.split(RECORD_SEP):
			fields = rec.split(FIELD_SEP)
			if len(fields) >= 4:
				parts.append(fields[3].strip(".,!?;: "))
		return " ".join(p for p in parts if p)
	return word_ipa


def _clause_texts(records, text):
	"""Each clause's own text. eSpeak's clause reader looks one character ahead,
	so the end it reports lies inside the next clause's first word; it is pulled
	back to after the space or punctuation (PiperPhonemes.alignToText)."""
	out, prev = [], 0
	for i, fields in enumerate(records):
		start = min(int(fields[1]), len(text)) if i == 0 else prev
		end = max(start, min(int(fields[2]), len(text)))
		if i + 1 < len(records) and end < len(text):
			back = end
			while back > start and (text[back - 1].isalnum() or text[back - 1] in "\u200c\u200d"
					or unicodedata.category(text[back - 1]).startswith("M")):
				back -= 1
			if back > start:
				end = back
		out.append(text[start:end])
		prev = end
	return out


def phoneme_chunks(nv, voice, text, first=60, later=220, cap=0, tie=0, clause_transform=None):
	"""eSpeak's clauses, grouped into model runs: sentences, cut at clause ends past a budget."""
	ptr = nv.nv_phonemize((voice or "en").encode(), text.encode("utf-8", "ignore"), tie)
	if not ptr:
		return []
	try:
		raw = ctypes.string_at(ptr).decode("utf-8", "replace")
	finally:
		nv.nv_free(ptr)
	raw = doubled_stops(voice, raw)
	chunks, ipa = [], ""
	records = [f for f in (r.split(FIELD_SEP) for r in raw.split(RECORD_SEP)) if len(f) >= 4]
	texts = None
	if clause_transform is not None:
		try:
			texts = _clause_texts(records, text)
		except ValueError:
			pass
	for i, fields in enumerate(records):
		ends, clause = fields[0] == "S", fields[3]
		if texts is not None:
			try:
				clause = clause_transform(texts[i], ends)
			except Exception:
				pass
		if cap and ipa and len(ipa) + len(clause) > cap:
			chunks.append((ipa, False))
			ipa = ""
		while cap and len(clause) > cap:
			cut = clause.rfind(" ", 0, cap)
			cut = cut if cut > 0 else cap
			chunks.append((clause[:cut], False))
			clause = clause[cut:].lstrip()
		ipa += clause
		if ends or len(ipa) >= (later if chunks else first):
			chunks.append((ipa, ends))
			ipa = ""
	if ipa:
		chunks.append((ipa, True))
	return chunks


# Voice kinds


def _fade_edges(ptr, start, end, sample_rate, fade_in, fade_out, hissy_start=False):
	"""Ramp cut boundaries over ~5-10 ms so trimming or lead-in slicing never clicks."""
	if end <= start or sample_rate <= 0:
		return
	n_span = end - start
	buf = (c_float * end).from_address(ptr)
	if fade_in:
		n = min(n_span // 2, sample_rate // (100 if hissy_start else 200))
		for i in range(n):
			buf[start + i] *= i / n
	if fade_out:
		n = min(n_span // 2, sample_rate // 200)
		for i in range(n):
			buf[end - 1 - i] *= i / n


def _soft_limit(ptr, count, gain, knee=0.7):
	"""PiperAudio.limit: bend spikes above knee smoothly toward 1.0 instead of ducking a whole chunk."""
	if count <= 0 or gain <= 0:
		return
	room = 1.0 - knee
	inv_room = 1.0 / room
	inv_gain = 1.0 / gain
	thresh = knee * inv_gain
	buf = (c_float * count).from_address(ptr)
	for i in range(count):
		x = buf[i]
		ax = x if x >= 0.0 else -x
		if ax > thresh:
			limited = knee + room * math.tanh((ax * gain - knee) * inv_room)
			buf[i] = (limited if x >= 0.0 else -limited) * inv_gain


class _SessionHandle:
	"""Shared ONNX Runtime session wrapper that closes the native session on last release."""

	def __init__(self, real, release):
		self._real = real
		self._release = release
		self._closed = False

	@property
	def inputs(self):
		return self._real.inputs

	@property
	def outputs(self):
		return self._real.outputs

	def run(self, feeds, outputs=None):
		return self._real.run(feeds, outputs)

	def close(self):
		if not self._closed:
			self._closed = True
			self._release()

	def __del__(self):
		try:
			self.close()
		except Exception:
			pass


class Voice:
	"""One installed voice; subclasses build model inputs."""

	min_model_speed = 0.5
	max_model_speed = 1.8
	pocket = False
	uses_noise = False
	_NON_SPEECH_KEYS = ("^", "$", "<sp>", "_", " ", ",", ".", "?", "!", ";", ":", "—", "…", '"', "“", "”", "(", ")",
		# Letter voices' own marks (Indic, Arabic, CJK) and quotes.
		"'", "‘", "’", "-", "–", "।", "॥", "،", "؛", "؟", "۔", "。", "¿", "¡")

	def __init__(self, nv, config, files, threads, opener=Session):
		self.nv, self.config, self.files = nv, config, files
		self._opener = opener
		self.session = None
		self.levels = {}  # speaker id -> running RMS of that speaker's speech
		# Speaking style: multipliers of the voice's noise_scale and noise_w (Android's
		# piper_style: steady 0.5/0.5, natural 1/1, lively 1.3/1.25); VITS voices only.
		self.noise = (1.0, 1.0)
		try:
			self.session = self.open(files("model.onnx"), threads)
			self.warm_up()
		except BaseException:
			# A failed construction must not leak the opened session (its
			# shared-session refcount would never come back down).
			self.close()
			raise

	@property
	def level(self):
		levels = getattr(self, "levels", None)
		if levels is not None:
			return levels.get(getattr(self.config, "speaker", 0))
		return getattr(self, "_level", None)

	@level.setter
	def level(self, value):
		levels = getattr(self, "levels", None)
		if levels is None:
			levels = self.levels = {}
		levels[getattr(self.config, "speaker", 0)] = value

	def open(self, path, threads, fold=False):
		opener = getattr(self, "_opener", Session)
		return opener(self.nv, path, threads, optimized_copy(path), fold)

	def _warmup_token(self):
		ids = self.config.ids
		for k in ("a", "ə"):
			if ids.get(k):
				return k
		for k, v in ids.items():
			if len(k) == 1 and k.isalpha() and v:
				return k
		for k, v in ids.items():
			if k not in self._NON_SPEECH_KEYS and not k.startswith("<") and v:
				return k
		return None

	def warm_up(self):
		"""Warm ONNX Runtime once after loading so first spoken phrase avoids JIT stall."""
		try:
			tok = self._warmup_token()
			if tok is not None:
				self.render(tok, 1.0)
		except Exception:
			pass

	def close(self):
		session = getattr(self, "session", None)
		if session is not None:
			session.close()
			self.session = None

	def target_speed(self, speed):
		"""Effective speech rate after per-voice pacing (Android TinyVoca.pace / TinyIndic.pace)."""
		return speed

	def clamp_model_speed(self, target):
		return max(self.min_model_speed, min(self.max_model_speed, target))

	def model_speed(self, speed):
		return self.clamp_model_speed(self.target_speed(speed))

	def _has_speech(self, ids, extra=()):
		c_ids = self.config.ids
		non_speech = {c_ids[k][0] for k in self._NON_SPEECH_KEYS if k in c_ids and c_ids[k]} | set(extra)
		return any(t not in non_speech for t in ids)

	def chunks(self, text):
		return phoneme_chunks(self.nv, self.config.espeak_voice, text)

	def render(self, chunk, model_speed):
		raise NotImplementedError

	def audio_output(self, outs):
		return outs[self.session.outputs[0]]


class PiperVoice(Voice):
	uses_noise = True
	_DECODE_OVERLAP = 12
	_FIRST_PIECE_S = 0.3
	_MIN_PIECE_S = 1.0
	_DECODE_SPEED_MARGIN = 0.7

	def __init__(self, nv, config, files, threads, opener=Session):
		self.decoder = None
		self.session = None
		self.split = False
		self._has_durations = False
		self.decode_speed = 0.0
		self.tashkeel = None
		self._lt = None
		self._spell = naturalText.number_words(config.family) if config.reads_letters else None
		self._opener = opener
		self.nv, self.config, self.files = nv, config, files
		self._threads = threads
		self.levels = {}
		self.noise = (1.0, 1.0)
		try:
			self._open_model(files("model.onnx"), threads)
			if config.tashkeel:
				try:
					tpath = files(naturalText.Tashkeel.MODEL_FILE)
				except Exception:
					tpath = None
				if tpath and os.path.isfile(tpath):
					try:
						self.tashkeel = naturalText.Tashkeel(self.nv, tpath)
					except Exception:
						self.tashkeel = None
			if config.kind == "lithuanian":
				self._lt = naturalText.LithuanianPhonemes.shared()
			self._probe_split(files, threads)
			self.warm_up()
		except BaseException:
			# As in Voice: never leak a half-built voice's sessions.
			self.close()
			raise

	def _probe_split(self, files, threads):
		"""Run encoder+decoder once: a split whose boundary tensor types the
		decoder graph declares wrong would otherwise load fine and then fail
		every render. Fall back to the whole model instead."""
		if not getattr(self, "split", False) or self.decoder is None:
			return
		try:
			self._run_ids(self.ids("a"), 1.0)
		except Stopped:
			return  # speech was stopped meanwhile: says nothing about the split
		except Exception:
			for attr in ("decoder", "session"):
				sess = getattr(self, attr, None)
				if sess is not None:
					try:
						sess.close()
					except Exception:
						pass
					setattr(self, attr, None)
			self.split = False
			self._has_durations = False
			self.session = self.open(files("model.onnx"), threads)

	def _open_model(self, model_path, threads):
		opener = getattr(self, "_opener", Session)
		if os.path.isfile(model_path) and not model_path.endswith(".ort") and os.path.getsize(model_path) > 0:
			enc_ort = f"{model_path}.{ORT_TAG}.enc.ort"
			dec_ort = f"{model_path}.{ORT_TAG}.dec.ort"
			if os.path.isfile(enc_ort) and os.path.isfile(dec_ort):
				try:
					self.session = opener(self.nv, enc_ort, threads, None, False)
					self.decoder = opener(self.nv, dec_ort, threads, None, False)
					self.split = True
					self._has_durations = len(self.session.outputs) > len(self.decoder.inputs)
					return
				except Exception:
					for sess_attr in ("session", "decoder"):
						s = getattr(self, sess_attr, None)
						if s is not None:
							try:
								s.close()
							except Exception:
								pass
							setattr(self, sess_attr, None)
			enc_tmp = f"{model_path}.{ORT_TAG}.enc.tmp"
			dec_tmp = f"{model_path}.{ORT_TAG}.dec.tmp"
			try:
				if naturalSplit.split_vits(model_path, enc_tmp, dec_tmp):
					self.session = opener(self.nv, enc_tmp, threads, enc_ort, False)
					self.decoder = opener(self.nv, dec_tmp, threads, dec_ort, False)
					self.split = True
					with contextlib.suppress(OSError):
						os.remove(optimized_copy(model_path))  # the whole copy, from before the split
					self._has_durations = len(self.session.outputs) > len(self.decoder.inputs)
					return
			except Exception:
				for sess_attr in ("session", "decoder"):
					s = getattr(self, sess_attr, None)
					if s is not None:
						try:
							s.close()
						except Exception:
							pass
						setattr(self, sess_attr, None)
			finally:
				for tmp in (enc_tmp, dec_tmp):
					try:
						if os.path.isfile(tmp):
							os.remove(tmp)
					except OSError:
						pass
			aligned_ort = optimized_copy(model_path)
			if not os.path.isfile(aligned_ort):
				aligned_tmp = f"{model_path}.{ORT_TAG}.aligned.tmp"
				try:
					if naturalSplit.add_duration_output(model_path, aligned_tmp):
						self.session = opener(self.nv, aligned_tmp, threads, aligned_ort, False)
						self._has_durations = len(self.session.outputs) > 1
						return
				except Exception:
					pass
				finally:
					try:
						if os.path.isfile(aligned_tmp):
							os.remove(aligned_tmp)
					except OSError:
						pass
		self.session = self.open(model_path, threads)

	def close(self):
		for attr in ("tashkeel", "decoder", "session"):
			s = getattr(self, attr, None)
			if s is not None:
				try:
					s.close()
				except Exception:
					pass
				setattr(self, attr, None)

	def warm_up(self):
		try:
			c = self.config
			pad, bos, eos = c.ids.get("_"), c.ids.get("^"), c.ids.get("$")
			tok = self._warmup_token()
			if not (pad and bos and eos and tok):
				return
			v = c.ids[tok]
			if not isinstance(v, (list, tuple)):
				return
			ids = [bos[0], pad[0], v[0], pad[0], v[0], pad[0], eos[0]]
			self._run_ids(ids, 1.0, lead=0)
		except Exception:
			pass

	def chunks(self, text, model_speed=1.0):
		c = self.config
		if not c.reads_letters:
			if self.tashkeel is not None:
				text = self.tashkeel.apply(text)
			lt = getattr(self, "_lt", None)
			transform = None
			if lt is not None:
				wfn = _phonemize_word_fn(self.nv, c.espeak_voice or "lt")
				transform = lambda clause_txt, ends: lt.sentence(clause_txt, wfn)
			out = phoneme_chunks(self.nv, c.espeak_voice, text, clause_transform=transform)
			if c.final_stop:
				# A closing "." on chunks that end a sentence only (Android's
				# rule): tokens() used to add one to EVERY chunk, giving long
				# sentences a falling full stop at each 60/220-phoneme cut.
				out = [(ipa + "." if ends and ipa.rstrip()[-1:] not in ".!?,;:" else ipa, ends)
					for ipa, ends in out]
			return out
		spell = getattr(self, "_spell", None)
		out = []
		for sentence in text_sentences(text):
			if spell is not None:
				sentence = spell(sentence)
			if c.final_stop and sentence and sentence[-1] not in ".!?,;:।":
				sentence += "."
			# Every letter voice gets a run-length cap (not only the short-chunk
			# ones): one unpunctuated OCR/list sentence must not become a
			# single model run of thousands of ids.
			budget = 70 if c.short_chunks else 270
			pieces = _split_sentence_budget(sentence, budget) if len(sentence) > budget else [sentence]
			out += [(p, i == len(pieces) - 1) for i, p in enumerate(pieces)]
		return out

	def tokens(self, chunk):
		c = self.config
		if c.reads_letters:
			if c.family == "en":
				chunk = re.sub(r"\.+\s*$", ",", chunk)
			out = []
			for ch in unicodedata.normalize("NFC", chunk).lower().translate(c.text_fold):
				out += [ch] if ch in c.ids else list(unicodedata.normalize("NFD", ch))
			return out
		ipa = chunk  # final_stop's "." is added in chunks(), per sentence
		if c.spellings:
			ipa = unicodedata.normalize("NFC", ipa)
			for pattern, repl in c.spellings:
				ipa = pattern.sub(lambda _m, r=repl: r, ipa)
		phones = list(unicodedata.normalize("NFD", ipa))
		if not c.clusters:
			return phones
		merged, i = [], 0
		while i < len(phones):
			for cluster in c.clusters:
				if phones[i: i + len(cluster)] == cluster:
					merged.append("".join(cluster))
					i += len(cluster)
					break
			else:
				merged.append(phones[i])
				i += 1
		return merged

	def ids(self, chunk, word_starts=None):
		c = self.config
		pad = c.ids.get("_", [0])
		ids = list(c.ids.get("^", [])) + list(pad)
		in_word = False
		non_word = set("^$_\t\r\n ,.?!;:—…\"“”()")
		for p in self.tokens(chunk):
			mapped = c.ids.get(p) or c.ids.get(unicodedata.normalize("NFKC", p))
			if mapped:
				if word_starts is not None:
					if p in non_word or p.isspace():
						in_word = False
					elif not in_word:
						word_starts.append(len(ids))
						in_word = True
				ids += list(mapped) + list(pad)
		return ids + list(c.ids.get("$", []))

	def _vits_feeds(self, ids, model_speed):
		c = self.config
		names = self.session.inputs
		length = c.length_scale / model_speed
		noise, noise_w = c.noise_scale * self.noise[0], c.noise_w * self.noise[1]
		feeds = {}
		if "x" in names:  # MMS export
			feeds["x"] = Tensor.make(self.nv, INT64, ids, [1, len(ids)])
			feeds["x_length"] = Tensor.make(self.nv, INT64, [len(ids)], [1])
			feeds["noise_scale"] = Tensor.make(self.nv, FLOAT, [noise], [1])
			feeds["length_scale"] = Tensor.make(self.nv, FLOAT, [length], [1])
			feeds["noise_scale_w"] = Tensor.make(self.nv, FLOAT, [noise_w], [1])
		else:
			feeds["input"] = Tensor.make(self.nv, INT64, ids, [1, len(ids)])
			feeds["input_lengths"] = Tensor.make(self.nv, INT64, [len(ids)], [1])
			feeds["scales"] = Tensor.make(self.nv, FLOAT, [noise, length, noise_w], [3])
		if "sid" in names:
			feeds["sid"] = Tensor.make(self.nv, INT64, [c.speaker], [1])
		return feeds

	def _piece_spans(self, word_starts, durs, lead_frames, total_frames, eff_decode_speed):
		c = self.config
		active = total_frames - lead_frames
		if not durs or len(word_starts) < 2 or eff_decode_speed <= 0 or active <= 0:
			return [(lead_frames, total_frames)]
		speed = eff_decode_speed * self._DECODE_SPEED_MARGIN
		pos = [0.0]
		id_idx = 0
		at = 0.0
		for w in word_starts[1:]:
			while id_idx < w and id_idx < len(durs):
				at += durs[id_idx]
				id_idx += 1
			pos.append(max(0.0, at - lead_frames))
		if self.level is not None and speed >= 1.0:
			first_min = math.ceil(self._FIRST_PIECE_S * c.sample_rate / c.hop_length)
			n = len(pos)
			for first in range(1, n):
				if pos[first] < first_min:
					continue
				if active - pos[first] < first_min:
					break
				ends = [first]
				cur = first
				decoding = 0.0
				ok = True
				while decoding + (active - pos[cur] + self._DECODE_OVERLAP) / speed > pos[cur]:
					nxt = -1
					for w in range(cur + 1, n):
						if decoding + (pos[w] - pos[cur] + 2 * self._DECODE_OVERLAP) / speed <= pos[cur]:
							nxt = w
						else:
							break
					if nxt < 0:
						ok = False
						break
					decoding += (pos[nxt] - pos[cur] + 2 * self._DECODE_OVERLAP) / speed
					cur = nxt
					ends.append(cur)
				if ok:
					frames_cuts = [lead_frames + int(round(pos[idx])) for idx in ends]
					frames_cuts = [f for f in frames_cuts if lead_frames < f < total_frames]
					if frames_cuts:
						pts = [lead_frames] + frames_cuts + [total_frames]
						return list(zip(pts[:-1], pts[1:]))
		min_f = math.ceil(self._MIN_PIECE_S * c.sample_rate / c.hop_length)
		needed = max(min_f, math.ceil((active + self._DECODE_OVERLAP) / (1.0 + speed)))
		for p in pos[1:]:
			if p >= needed and active - p >= min_f:
				cut_f = lead_frames + int(round(p))
				if lead_frames < cut_f < total_frames:
					return [(lead_frames, cut_f), (cut_f, total_frames)]
		return [(lead_frames, total_frames)]

	def _decode_slice(self, dec_in, latents, channels, total_frames, cond_feeds, from_f, to_f):
		start = max(0, from_f - self._DECODE_OVERLAP)
		end = min(total_frames, to_f + self._DECODE_OVERLAP)
		span = end - start
		if span <= 0:
			return b""
		sub = (c_float * (channels * span))()
		for ch in range(channels):
			src_off = ch * total_frames + start
			dst_off = ch * span
			for k in range(span):
				sub[dst_off + k] = latents[src_off + k]
		feeds = {dec_in[0]: Tensor.make(self.nv, FLOAT, sub, [1, channels, span])}
		for name, val in cond_feeds.items():
			feeds[name] = val
		t0 = time.perf_counter()
		outs = self.decoder.run(feeds, self.decoder.outputs[:1])
		audio_t = outs[self.decoder.outputs[0]]
		_ashp, _atp, a_ptr, a_cnt = audio_t.info()
		dt = max(1e-6, time.perf_counter() - t0)
		spd = (a_cnt / self.config.sample_rate) / dt
		self.decode_speed = spd if self.decode_speed == 0.0 else 0.7 * self.decode_speed + 0.3 * spd
		hop = max(1, a_cnt // span)
		fi = max(0, min(a_cnt, (from_f - start) * hop))
		ti = max(fi, min(a_cnt, a_cnt - (end - to_f) * hop))
		if ti <= fi:
			return b""
		return ctypes.string_at(a_ptr + 4 * fi, 4 * (ti - fi))

	def render_pieces(self, chunk, model_speed, residual_speed, emit, stopped):
		"""Encode once and decode word-aligned pieces so long chunks start speaking faster."""
		if not getattr(self, "split", False) or self.decoder is None:
			t = self.render(chunk, model_speed)
			if t is not None:
				emit(t, True, True)
			return t
		c = self.config
		word_starts = []
		ids = self.ids(chunk, word_starts=word_starts)
		if len(ids) < 4 or not self._has_speech(ids):
			return None
		lead = 0
		if c.reads_letters and c.sample_rate == 22050 and c.lead_in and len(self.session.outputs) > len(self.decoder.inputs):
			pad = c.ids.get("_")
			if pad and len(pad) == 1:
				lead = _LEAD_IN
				ids = ids[:1] + [pad[0]] * lead + ids[1:]
				word_starts = [ws + lead for ws in word_starts]
		feeds = self._vits_feeds(ids, model_speed)
		outs = self.session.run(feeds, self.session.outputs)
		dec_in = self.decoder.inputs
		lat_t = outs[dec_in[0]]
		lat_shp, lat_tp, lat_ptr, lat_cnt = lat_t.info()
		if lat_tp != FLOAT or not lat_ptr or lat_cnt <= 0 or len(lat_shp) < 3:
			return None
		channels, total_frames = int(lat_shp[-2]), int(lat_shp[-1])
		latents = (c_float * lat_cnt).from_address(lat_ptr)
		# Hold conditioning tensors on the stack during all piece decodes.
		cond_feeds = {}
		for name in dec_in[1:]:
			ct = outs[name]
			cshp, ctp, cptr, ccnt = ct.info()
			ctype = c_int64 if ctp == INT64 else c_float
			raw = (ctype * ccnt).from_address(cptr) if ccnt > 0 and cptr else (ctype * 0)()
			cond_feeds[name] = Tensor.make(self.nv, ctp, raw, cshp)
		durs = None
		if len(self.session.outputs) > len(dec_in):
			dt_name = self.session.outputs[-1]
			_ds, _dt, _dp, dcnt = outs[dt_name].info()
			if _dt == FLOAT and _dp and dcnt == len(ids):
				durs = list((c_float * dcnt).from_address(_dp))
		lead_frames = min(total_frames, sum(round(d) for d in durs[:lead + 1])) if (lead and durs) else 0
		eff_spd = self.decode_speed / max(1.0, residual_speed)
		spans = self._piece_spans(word_starts, durs, lead_frames, total_frames, eff_spd)
		raw_parts = []
		n_spans = len(spans)
		for idx, (f0, f1) in enumerate(spans):
			if stopped():
				raise Stopped()
			pcm_bytes = self._decode_slice(dec_in, latents, channels, total_frames, cond_feeds, f0, f1)
			if not pcm_bytes:
				continue
			raw_parts.append(pcm_bytes)
			piece = _CachedAudio(pcm_bytes, 0)
			emit(piece, idx == 0, idx == n_spans - 1)
		if not raw_parts:
			return None
		return _CachedAudio(b"".join(raw_parts), 0)

	def render(self, chunk, model_speed):
		c = self.config
		ids = self.ids(chunk)
		if len(ids) < 4 or not self._has_speech(ids):
			return None
		lead = 0
		# Lead-in blanks are only cut again when a durations output exists to
		# measure them by (the same condition render_pieces uses); otherwise
		# the garble the lead-in exists to hide would be spoken.
		has_durations = getattr(self, "_has_durations", None)
		if has_durations is None:
			has_durations = len(self.session.outputs) > 1
		if c.reads_letters and c.sample_rate == 22050 and c.lead_in and has_durations:
			pad = c.ids.get("_")
			if pad and len(pad) == 1:
				lead = _LEAD_IN
				ids = ids[:1] + [pad[0]] * lead + ids[1:]
		return self._run_ids(ids, model_speed, lead)

	def _run_ids(self, ids, model_speed, lead=0):
		c = self.config
		if getattr(self, "split", False) and self.decoder is not None:
			feeds = self._vits_feeds(ids, model_speed)
			outs = self.session.run(feeds, self.session.outputs)
			dec_in = self.decoder.inputs
			lat_t = outs[dec_in[0]]
			lat_shp, lat_tp, lat_ptr, lat_cnt = lat_t.info()
			if lat_tp != FLOAT or not lat_ptr or lat_cnt <= 0 or len(lat_shp) < 3:
				return None
			channels, total_frames = int(lat_shp[-2]), int(lat_shp[-1])
			latents = (c_float * lat_cnt).from_address(lat_ptr)
			cond_feeds = {}
			for name in dec_in[1:]:
				ct = outs[name]
				cshp, ctp, cptr, ccnt = ct.info()
				ctype = c_int64 if ctp == INT64 else c_float
				raw = (ctype * ccnt).from_address(cptr) if ccnt > 0 and cptr else (ctype * 0)()
				cond_feeds[name] = Tensor.make(self.nv, ctp, raw, cshp)
			pcm_bytes = self._decode_slice(dec_in, latents, channels, total_frames, cond_feeds, 0, total_frames)
			out = _CachedAudio(pcm_bytes, 0)
			if lead and len(self.session.outputs) > len(dec_in):
				d_shape, d_type, d_ptr, d_count = outs[self.session.outputs[-1]].info()
				if d_type == FLOAT and d_ptr and d_count == len(ids):
					n_lead = min(d_count, lead + 1)
					durs = (c_float * n_lead).from_address(d_ptr)
					out.lead_samples = sum(round(d) for d in durs) * c.hop_length
			return out
		feeds = self._vits_feeds(ids, model_speed)
		want = self.session.outputs[:2] if lead else self.session.outputs[:1]
		outs = self.session.run(feeds, want)
		audio = self.audio_output(outs)
		if lead and len(want) > 1:
			d_shape, d_type, d_ptr, d_count = outs[want[1]].info()
			# Only a durations tensor (one value per input id) may be read as
			# durations; anything else would trim real speech.
			if d_type == FLOAT and d_ptr and d_count == len(ids):
				n_lead = min(d_count, lead + 1)
				durs = (c_float * n_lead).from_address(d_ptr)
				audio.lead_samples = sum(round(d) for d in durs) * c.hop_length
		return audio


def slow_above_normal(speed):
	"""TinyIndic.pace: up to 11% slower from 2x up, for voices that keep the asked rate."""
	return speed * (1 - 0.11 * max(0.0, min(1.0, speed - 1)))


class KittenVoice(Voice):
	max_model_speed = 1.25
	DIM = 256
	styles = None

	def open(self, path, threads, fold=False):
		# Straight from the model, with no saved copy: ONNX Runtime folds weights only in a
		# model of its original format, and a folded copy took 67 MB of disk to save 0.1 s.
		for old in glob.glob(glob.escape(path) + ".*.ort"):
			with contextlib.suppress(OSError):
				os.remove(old)
		return getattr(self, "_opener", Session)(self.nv, path, threads, None, True)

	def target_speed(self, speed):
		return slow_above_normal(speed)

	def chunks(self, text):
		tie = ord("^") if self.config.replace else 0
		return phoneme_chunks(self.nv, self.config.espeak_voice, text, cap=400, tie=tie)

	def ids(self, ipa, end=True):
		c = self.config
		space, comma = c.ids.get(" "), c.ids.get(",")
		s = ipa.strip()
		for a, b in c.replace:
			s = s.replace(a, b)
		out, in_word = [0], False
		for ch in s:
			if ch.isspace():
				if in_word and space:
					out.append(space[0])
				in_word = False
				continue
			if ch in "_^$":
				continue
			idv = c.ids.get(ch) or (comma if ch in "()" else None)
			parts = [idv] if idv else [c.ids[p] for p in unicodedata.normalize("NFD", ch) if p in c.ids]
			if not parts:
				continue
			in_word = in_word or ch not in ",.?!;:—…\"“”"
			out += [p[0] for p in parts]
		if len(out) > 1 and space and out[-1] == space[0]:
			out.pop()
		return out + ([10, 0] if end else [0])

	def render(self, chunk, model_speed):
		ids = self.ids(chunk)
		if not self._has_speech(ids, extra=(0, 10)):
			return None
		if self.styles is None:
			# The style pack (510 x 256 floats, 0.5 MB, for each speaker), read once instead of per chunk.
			with open(self.files("style.bin"), "rb") as f:
				self.styles = f.read()
		rows = len(self.styles) // (self.DIM * 4) // max(1, self.config.num_speakers)
		at = (self.config.speaker * rows + max(0, min(len(ids) - 1, rows - 1))) * self.DIM * 4
		style = (c_float * self.DIM).from_buffer_copy(self.styles, at)
		feeds = {
			"input_ids": Tensor.make(self.nv, INT64, ids, [1, len(ids)]),
			"style": Tensor.make(self.nv, FLOAT, style, [1, self.DIM]),
			"speed": Tensor.make(self.nv, FLOAT, [model_speed / self.config.length_scale], [1]),
		}
		return self.audio_output(self.session.run(feeds, self.session.outputs[:1]))


class ParadeeVoice(KittenVoice):
	def open(self, path, threads, fold=False):
		return Voice.open(self, path, threads, fold)

	def chunks(self, text):
		if self.config.tones:
			text = tiny_tonal_text(text)
		return phoneme_chunks(self.nv, self.config.espeak_voice, text, cap=400)

	def ids(self, ipa):
		return super().ids(ipa, end=False)

	def render(self, chunk, model_speed):
		ids = self.ids(chunk)
		if not self._has_speech(ids, extra=(0, 10)):
			return None
		feeds = {
			"input_ids": Tensor.make(self.nv, INT64, ids, [1, len(ids)]),
			"speed": Tensor.make(self.nv, FLOAT, [model_speed / self.config.length_scale], [1]),
		}
		if "voice" in self.session.inputs:
			feeds["voice"] = Tensor.make(self.nv, INT64, [self.config.speaker], [1])
		return self.audio_output(self.session.run(feeds, self.session.outputs[:1]))


_INDIC_MARKS = "ʰʱːˑʲʼ"
_INDIC_VOWELS = "aeiouəɛɔɪʊæɐɨʉɯ"


def _indic_canon(tokens, f, out):
	"""TinyIndic.canonInto: eSpeak tokens of a word -> (phone, nasal), before the final map."""
	for t in tokens:
		t = unicodedata.normalize("NFC", t)
		for mark in ("ˈ", "ˌ", "ʲ", "+", "ʼ"):
			t = t.replace(mark, "")
		if not t or any(ch.isdigit() for ch in t):
			continue
		half = len(t) // 2
		if len(t) > 1 and len(t) % 2 == 0 and t[:half] == t[half:]:
			_indic_canon([t[:half], t[:half]], f, out)
			continue
		nasal = 0
		nfd = unicodedata.normalize("NFD", t)
		if "\u0303" in nfd:
			nasal = 1
			t = unicodedata.normalize("NFC", nfd.replace("\u0303", ""))
		visarga = t.endswith("ʰχ") and t not in f["split"]
		if visarga:
			t = t[:-2]
		parts = f["split"].get(t)
		if parts is not None:
			out += [(f["map"].get(x, x), nasal if k == 0 else 0) for k, x in enumerate(parts)]
		else:
			t = f["canon"].get(t, t)
			base = t[:-1] if len(t) > 1 and t.endswith("ː") else None
			if base is not None and base.rstrip("ʰʱ") not in _INDIC_VOWELS:
				c = f["canon"].get(base, base)
				out += [(c, 0), (c, 0)]
				continue
			out.append((t, nasal))
		if visarga:
			out.append(("ɦ", 0))


def tiny_indic_ids(ipa, f, ids):
	"""TinyIndic.ids: (tokens, nasal) for a chunk's eSpeak IPA, tables from the config's "indic" block."""
	tokens, nasal = [ids["^"][0]], [0]
	join = sorted(f["join"], key=len, reverse=True)
	first_phone = f.get("first_phone", 0)  # only Bengali's hosted config has it (Android: optInt)
	after_phone, last_mark = False, None
	for word in ipa.split():
		core = word.strip(",.?!;:\"'()—…")
		phones = []
		if core:
			split, i = [], 0
			while i < len(core):
				tok = next((k for k in join if core.startswith(k, i)), core[i])
				i += len(tok)
				while i < len(core) and (core[i] in _INDIC_MARKS or 0x300 <= ord(core[i]) < 0x370):
					tok += core[i]
					i += 1
				split.append(tok)
			raw = []
			_indic_canon(split, f, raw)
			for p, n in raw:
				p = f["map"].get(p, p) if p in f["map"] else p
				if p is not None:
					phones.append((p, n))
		if phones:
			if after_phone:
				tokens.append(ids["<sp>"][0])
				nasal.append(0)
			for p, n in phones:
				p = f["fix"].get(p, p)
				idv = ids.get(p)
				tokens.append(idv[0] if idv and idv[0] >= first_phone else ids["<unk>"][0])
				nasal.append(n)
			after_phone, last_mark = True, None
		tail = word[len(word.rstrip(",.?!;:")):]
		if tail and len(tokens) > 1 and tail[0] != last_mark:
			tokens.append(ids[tail[0]][0])
			nasal.append(0)
			last_mark, after_phone = tail[0], False
	if last_mark is None or len(tokens) == 1:
		tokens.append(ids["."][0])
		nasal.append(0)
	return tokens + [ids["$"][0]], nasal + [0]


def _tonal_word(word, c, keys):
	"""One eSpeak word -> its syllables, [([(phone, place)...], tone)...]; places: 0 onset, 1 vowel, 2 coda."""
	plain, marks = "", []
	# ɜː is the English vowel of "bird", ɜ alone a tone
	for ch in word.replace("ˈ", "").replace("ˌ", "").replace("ɜː", "ɤ"):
		if ch in c.tones:
			marks.append((len(plain), c.tones[ch]))
		else:
			plain += ch
	phones, i = [], 0  # (phone, where it starts in plain)
	while i < len(plain):
		used, sounds = next(((a, b) for a, b in c.replace if plain.startswith(a, i)), (None, None))
		if used is None:
			used = sounds = next((k for k in keys if plain.startswith(k, i)), "")
		j = 0
		while j < len(sounds):
			k = next((k for k in keys if sounds.startswith(k, j)), None)
			if k:
				phones.append((k, i))
			j += len(k) if k else 1
		i += len(used) or 1
	vowels = [n for n, (p, _) in enumerate(phones) if p[0] in "ieɛɯɤəauoɔ"]
	if not vowels:
		return [([(p, 0) for p, _ in phones], 1)] if phones else []
	out, start = [], 0
	for n, v in enumerate(vowels):
		last = n + 1 == len(vowels)
		end = len(phones) if last else vowels[n + 1]
		to = len(plain) if last else phones[end][1]
		if not last:  # the last consonant before the next vowel (and its w) starts that syllable
			if end - 1 > v and phones[end - 1][0] == "w":
				end -= 1
			if end - 1 > v:
				end -= 1
		tone = next((t for at, t in marks if phones[v][1] < at <= to), 1)
		out.append(([(p, 1 if m == v or m < v and p == "w" else 0 if m < v else 2)
			for m, (p, _) in enumerate(phones[start:end], start)], tone))
		start = end
	return out


def tiny_tonal_text(text):
	"""eSpeak says ưu as iu ("lưu", save, like "liu"): written ưo it comes out as "yɔ", which the config makes ɯw."""
	return re.sub("([ưứừửữựƯỨỪỬỮỰ])[uU]", r"\1o", text)


def tiny_tonal_ids(ipa, c, keys, end_mark="."):
	"""TinyTonal.java: tokens, and tone * 4 + place in the syllable where stress goes."""
	tokens, extra = [c.ids["^"][0]], [3]
	after_sound, last = False, ""
	for word in ipa.split():
		core = word.rstrip(",.?!;:")
		for phones, tone in _tonal_word(core, c, keys):
			if after_sound:
				tokens.append(c.ids["<sp>"][0])
				extra.append(3)
			for p, place in phones:
				tokens.append(c.ids[p][0])
				extra.append(tone * 4 + place)
			after_sound, last = True, ""
		mark = word[len(core):len(core) + 1]
		if mark and mark != last and mark in c.ids and len(tokens) > 1:
			tokens.append(c.ids[mark][0])
			extra.append(3)
			after_sound, last = False, mark
	if after_sound or len(tokens) == 1:
		tokens.append((c.ids.get(end_mark) or c.ids["."])[0])
		extra.append(3)
	return tokens + [c.ids["$"][0]], extra + [3]


class TinyVocaVoice(Voice):
	max_model_speed = 1.25
	reader = None  # an eSpeak voice, or the path of a dictionary (nv_phonemize)
	_PACE_AT = (1.0, 1.1, 1.2, 1.3, 1.6, 1.8)
	_PACE = (0.876, 0.833, 0.808, 0.801, 0.796, 0.772)

	def __init__(self, nv, config, files, threads, opener=Session):
		try:
			# Before super(): its warm-up render already needs them.
			self.keys = sorted((k for k in config.ids if not k.startswith("<") and k not in "_^$"),
				key=len, reverse=True)
			self.reader = files(config.dictionary) if config.dictionary else config.espeak_voice
			super().__init__(nv, config, files, threads, opener=opener)
		except BaseException:
			try:
				self.close()
			except Exception:
				pass
			raise

	def target_speed(self, speed):
		"""Pace like the Piper voices at the same setting (TinyVoca.pace, TinyIndic.pace)."""
		if self.config.indic:
			return slow_above_normal(speed)
		at, pace = self._PACE_AT, self._PACE
		m = max(at[0], min(at[-1], speed))
		i = 1
		while i < len(at) - 1 and m > at[i]:
			i += 1
		t = (m - at[i - 1]) / (at[i] - at[i - 1])
		return speed * (pace[i - 1] + t * (pace[i] - pace[i - 1]))

	def chunks(self, text):
		if self.config.tones:
			text = tiny_tonal_text(text)
		return phoneme_chunks(self.nv, self.reader, text, cap=400)

	def ids(self, ipa, end_mark="."):
		c = self.config
		if c.tones:
			return tiny_tonal_ids(ipa, c, self.keys, end_mark)
		s = ipa.strip()
		if c.replace:
			out, i = [], 0
			while i < len(s):
				for a, b in c.replace:
					if s.startswith(a, i):
						out.append(b)
						i += len(a)
						break
				else:
					out.append(s[i])
					i += 1
			s = "".join(out)
		gap = c.ids["<sp>"][0]
		tokens, stress = [c.ids["^"][0]], [0]
		pending, in_word, i = 0, False, 0
		while i < len(s):
			ch = s[i]
			if ch in "ˈˌ":
				pending = 0 if not c.stress else 1 if ch == "ˈ" else 2
				i += 1
				continue
			if ch.isspace():
				if in_word:
					tokens.append(gap)
					stress.append(0)
				in_word = False
				i += 1
				continue
			match = next((k for k in self.keys if s.startswith(k, i)), None)
			used = len(match) if match else 1
			if match is None:
				match = c.fallback.get(ch)
				if match not in c.ids:
					i += 1
					continue
			mark = len(match) == 1 and match in ",.?!;:"
			in_word = in_word or not mark
			vowel = match == "n̩" or any(x in "aeiouæɐɑɒɔəɚɛɜɨɪʊʌᵻøœyɵɯ" for x in match)
			tokens.append(c.ids[match][0])
			stress.append(pending if pending and vowel else 0)
			if pending and vowel:
				pending = 0
			i += used
		if tokens[-1] == gap:
			tokens.pop()
			stress.pop()
		if not any(c.ids.get(m, [None])[0] == tokens[-1] for m in ",.?!;:"):
			close = c.ids.get(end_mark) or c.ids["."]
			tokens.append(close[0])
			stress.append(0)
		return tokens + [c.ids["$"][0]], stress + [0]

	def render(self, chunk, model_speed, end_mark="."):
		indic = self.config.indic
		tokens, stress = tiny_indic_ids(chunk, indic, self.config.ids) if indic else self.ids(chunk, end_mark)
		if indic and end_mark != "." and len(tokens) >= 2 and tokens[-2] == self.config.ids["."][0]:
			comma = self.config.ids.get(end_mark)
			if comma:
				tokens[-2] = comma[0]
		if not self._has_speech(tokens):
			return None
		n = len(tokens)
		one = [] if indic else [1]  # the Indic export takes true scalars
		feeds = {
			"tokens": Tensor.make(self.nv, INT64, tokens, [1, n]),
			"nasal" if indic else "stress": Tensor.make(self.nv, INT64, stress, [1, n]),
			"voice": Tensor.make(self.nv, INT64, [self.config.speaker], [1]),
			"speed": Tensor.make(self.nv, FLOAT, [model_speed / self.config.length_scale], one),
			"pitch_shift": Tensor.make(self.nv, FLOAT, [0.0], one),
			"pitch_range": Tensor.make(self.nv, FLOAT, [1.0], one),
		}
		if "pitch_offset" in self.session.inputs:
			feeds["pitch_offset"] = Tensor.make(self.nv, FLOAT, [self.config.pitch_offset] * n, [1, n])
		if indic:
			feeds["langs"] = Tensor.make(self.nv, INT64, [indic["language"]] * n, [1, n])
			feeds["style"] = Tensor.make(self.nv, INT64, [0], [1])
		return self.audio_output(self.session.run(feeds, self.session.outputs[:1]))


class _SentencePiece:
	"""SentencePiece unigram encoding (Pocket.Tokenizer)."""

	def __init__(self, path):
		with open(path, encoding="utf-8") as f:
			pieces = json.load(f)["pieces"]
		self.ids, self.scores, self.bytes = {}, [], {}
		self.unk, low, self.longest = 0, 0.0, 1
		for i, (piece, score, kind) in enumerate(pieces):
			self.scores.append(score)
			if kind == 1:
				self.ids[piece] = i
				low = min(low, score)
				self.longest = max(self.longest, len(piece))
			elif kind == 2:
				self.unk = i
			elif kind == 6 and len(piece) == 6 and piece.startswith("<0x"):
				self.bytes[int(piece[3:5], 16)] = i
		self.unknown_score = low - 10.0

	def encode(self, text):
		s = "▁" + text.replace(" ", "▁")
		n = len(s)
		best = [float("-inf")] * (n + 1)
		back = [(0, 0)] * (n + 1)
		best[0] = 0.0
		for i in range(n):
			if best[i] == float("-inf"):
				continue
			single = False
			for length in range(1, min(self.longest, n - i) + 1):
				pid = self.ids.get(s[i: i + length])
				if pid is None:
					continue
				single = single or length == 1
				score = best[i] + self.scores[pid]
				if score > best[i + length]:
					best[i + length], back[i + length] = score, (i, pid)
			if not single and best[i] + self.unknown_score > best[i + 1]:
				best[i + 1], back[i + 1] = best[i] + self.unknown_score, (i, -1)
		out, end = [], n
		while end > 0:
			start, pid = back[end]
			if pid >= 0:
				out.append(pid)
			else:
				out += [self.bytes.get(b, self.unk) for b in reversed(s[start:end].encode("utf-8"))]
			end = start
		return out[::-1]


class PocketVoice(Voice):
	"""Kyutai Pocket TTS 18M: a flow LM stepped frame by frame, Mimi decoding as it goes."""

	# Pocket takes no model speed input (Android: modelSpeed 1f, libsonic
	# does the rest): clamping to 1.0 leaves sonic to handle all rate scaling
	# including slow speeds below 1.0.
	min_model_speed = 1.0
	max_model_speed = 1.0
	pocket = True
	FIRST_FRAMES = 2

	def __init__(self, nv, config, files, threads, opener=Session):
		self.nv, self.config, self.files = nv, config, files
		self._opener = opener
		self.session = self.decoder = None
		try:
			with open(files("pocket.json"), encoding="utf-8") as f:
				self.meta = m = json.load(f)
			self.tokenizer = _SentencePiece(files("tokenizer.json"))
			self.session = self.open(files("model.onnx"), threads)
			self.decoder = self.open(files("decoder.onnx"), threads)
			with open(files("voice.bin"), "rb") as f:
				raw = f.read()
			per_position = 2 * m["layers"] * m["kv_heads"] * m["head_dim"]
			self.positions = len(raw) // 2 // per_position
			cache = (c_float * (len(raw) // 2))(*struct.unpack(f"<{len(raw) // 2}e", raw))
			self.past0 = Tensor.make(nv, FLOAT, cache,
				[m["layers"], 2, 1, self.positions, m["kv_heads"], m["head_dim"]])
			self.replace = {k: v for k, v in (m.get("replace_characters") or {}).items() if len(k) == 1}
			self.levels = {}
			self.warm_up()
		except BaseException:
			self.close()
			raise

	def warm_up(self):
		try:
			self.render_stream("Hi.", lambda *a: None, lambda: False)
		except Exception:
			pass

	def close(self):
		for session in (getattr(self, "session", None), getattr(self, "decoder", None)):
			if session is not None:
				session.close()

	def chunks(self, text, model_speed=1.0):
		return sentence_chunks(text, model_speed)

	def prepare(self, text, end_mark="."):
		m = self.meta
		t = "".join(self.replace.get(ch, ch) for ch in text.strip())
		t = re.sub(r"([.!?…])\s*[,;:]", r"\1", " ".join(t.split()))
		if not t or not any(ch.isalnum() for ch in t):
			return None, 0
		if m.get("remove_semicolons"):
			t = t.replace(";", ",")
		guess = 3 if len(t.split()) <= 4 else 1
		if m.get("capitalize_first_letter", True) and not t[0].isupper():
			t = t[0].upper() + t[1:]
		if m.get("append_terminal_punctuation", True):
			core = t.rstrip("\"'”’)]» ")
			if core and core[-1] not in ".!?…":
				if core[-1] in ",;:-–—":
					if end_mark != "," or core[-1] not in ",":
						t = core.rstrip(",;:-–— ") + end_mark + t[len(core):].strip()
				else:
					t += end_mark
		if m.get("pad_with_spaces_for_short_inputs") and len(t.split()) < 5:
			t = "        " + t
		after = m.get("frames_after_eos")
		return t, (after if after is not None else guess + 2)

	def render_stream(self, chunk, emit, stopped, end_mark="."):
		"""Audio of one chunk in growing pieces: emit(tensor) for each, as soon as it decodes."""
		m = self.meta
		text, stop_after = self.prepare(chunk, end_mark=end_mark)
		if not text:
			return
		tokens = self.tokenizer.encode(text)
		dim = m["latent_dim"]
		rng = random.Random(zlib.crc32(text.encode()))
		std = m["temperature"] ** 0.5
		max_len = int(-(-((len(tokens) / m["tokens_per_second"] + m["gen_seconds_padding"]) * 12.5) // 1))
		nv = self.nv
		zero_text = Tensor.make(nv, INT64, [], [1, 0])
		step = lambda tok, latent, noise, past, pos: self.session.run({  # noqa: E731
			"tokens": tok, "latent": latent, "noise": noise, "past": past,
			"offset": Tensor.make(nv, INT64, [pos], [1])}, ["present", "eos", "next"])
		outs = step(Tensor.make(nv, INT64, tokens, [1, len(tokens)]), Tensor.make(nv, FLOAT, [], [1, 0, dim]),
			Tensor.make(nv, FLOAT, [0.0] * dim, [1, dim]), self.past0, self.positions)
		latent = [float("nan")] * dim
		latents, eos_step, decoded, next_decode = [], -1, 0, self.FIRST_FRAMES
		state = Tensor.make(nv, FLOAT, bytes(4 * m["stream_decoder"]["state_size"]), [1, m["stream_decoder"]["state_size"]])
		offset = 0
		first = True

		def decode():
			nonlocal state, decoded, offset, first
			new = latents[decoded:]
			if not new:
				return
			flat = [x for frame in new for x in frame]
			res = self.decoder.run({
				"latents": Tensor.make(nv, FLOAT, flat, [1, len(new), dim]),
				"state": state,
				"offset": Tensor.make(nv, INT64, [offset], [1])}, ["audio", "state_out"])
			state = res["state_out"]
			decoded += len(new)
			offset += len(new) * m["stream_decoder"]["steps_per_frame"]
			emit(res["audio"], first)
			first = False

		for i in range(max_len):
			if stopped():
				raise Stopped()
			past = outs["present"]
			positions = past.info()[0][3]
			noise = [rng.gauss(0.0, std) for _ in range(dim)]
			outs = step(zero_text, Tensor.make(nv, FLOAT, latent, [1, 1, dim]), Tensor.make(nv, FLOAT, noise, [1, dim]),
				past, positions)
			if outs["eos"].floats()[0] > m["eos_threshold"] and eos_step < 0 and i >= m["min_frames_before_eos"]:
				eos_step = i
			if eos_step >= 0 and i >= eos_step + stop_after:
				break
			latent = outs["next"].floats()
			latents.append(latent)
			if len(latents) >= next_decode:
				decode()
				next_decode *= 2
		decode()


KINDS = {"espeak": PiperVoice, "text": PiperVoice, "lithuanian": PiperVoice, "kitten": KittenVoice,
	"paradee": ParadeeVoice, "tiny_voca": TinyVocaVoice, "pocket": PocketVoice}


def optimized_copy(model):
	"""<model>.<runtime>.ort beside a model: its graph optimized for this machine."""
	return f"{model}.{ORT_TAG}.ort"


ORT_TAG = "1.32.0"


class _CachedAudio:
	"""A phrase cache entry, looking like a model output Tensor to the speech loop.
	Each replay gets its own copy: the treble cut changes audio in place."""

	def __init__(self, data, lead):
		self.buf = (c_float * (len(data) // 4)).from_buffer_copy(data)
		self.lead_samples = lead

	def info(self):
		return [len(self.buf)], FLOAT, ctypes.addressof(self.buf), len(self.buf)


class PhraseCache:
	"""Raw model output of short chunks, replayed when the same chunk comes again.

	Screen readers repeat short phrases ("button", "link", menu names), so a
	repeat skips the model and speaks at once, as on Android (PiperPhraseCache).
	Keyed on everything that shapes the model's output: voice, speaker, model
	speed, style and the chunk itself. Speed, pitch, volume and levelling still
	apply on replay. Chunks up to 3 s, 16 MB in RAM, optional compressed disk tier."""

	MAX_SECONDS = 3.0
	MAX_BYTES = 16 << 20
	_MAGIC = b"NVPC2\n"

	def __init__(self, disk_dir=None, max_disk_bytes=24 << 20, disk_admit_after=2):
		self.entries = OrderedDict()
		self.size = 0
		self.lock = threading.Lock()
		self.hits = self.misses = 0
		self.disk_dir = disk_dir
		self.max_disk_bytes = max_disk_bytes
		self.disk_admit_after = disk_admit_after
		self._seen = OrderedDict()
		self._pending_disk = set()
		self._disk_writes = 0
		self._disk_writer = None
		self._closed = False
		# Bumped by forget(): a disk write submitted before its voice was
		# deleted must not recreate the file afterwards.
		self._forget_epoch = 0

	@staticmethod
	def _key_hash(key):
		# Files name their phrase by this hash only, never by its text: they
		# outlive NVDA, and what was spoken must not be readable in them.
		return hashlib.sha256(json.dumps(key, separators=(",", ":"), ensure_ascii=False).encode("utf-8")).hexdigest()

	def _disk_path(self, key):
		voice_key = str(key[0])
		safe_voice = re.sub(r"[^A-Za-z0-9_.\-]", "_", voice_key)
		h = self._key_hash(key)[:20]
		return os.path.join(self.disk_dir, f"{safe_voice}-{h}.zcache")

	def _read_disk(self, key):
		if not self.disk_dir:
			return None
		path = self._disk_path(key)
		try:
			with open(path, "rb") as f:
				if f.read(len(self._MAGIC)) != self._MAGIC:
					raise ValueError("an older format")  # removed below, written again when heard
				hdr = json.loads(f.readline().decode("utf-8"))
				if hdr["k"] != self._key_hash(key):
					return None
				data = zlib.decompress(f.read())
			if len(data) == 0 or len(data) % 4 != 0 or len(data) > int(4 * 48000 * self.MAX_SECONDS):
				return None
			return data, int(hdr.get("l", 0))
		except Exception:
			try:
				os.remove(path)
			except OSError:
				pass
			return None

	def _write_disk_async(self, key, data, lead):
		if not self.disk_dir:
			return
		path = self._disk_path(key)
		with self.lock:
			if self._closed or path in self._pending_disk:
				return
			self._pending_disk.add(path)
			epoch = self._forget_epoch
			if self._disk_writer is None:
				self._disk_writer = ThreadPoolExecutor(max_workers=1, thread_name_prefix="espeakAdvanced.cache")
			writer = self._disk_writer

		def work():
			trim = False
			try:
				os.makedirs(self.disk_dir, exist_ok=True)
				hdr = json.dumps({"k": self._key_hash(key), "l": lead}, separators=(",", ":")).encode("utf-8")
				payload = self._MAGIC + hdr + b"\n" + zlib.compress(data, level=3)
				tmp = f"{path}.{threading.get_ident()}.tmp"
				with open(tmp, "wb") as out:
					out.write(payload)
				with self.lock:
					# A submitted write finishes even when close() follows it
					# (shutdown waits for it); only forget() cancels it.
					still_wanted = self._forget_epoch == epoch
				if still_wanted:
					os.replace(tmp, path)
					with self.lock:
						self._disk_writes += 1
						trim = (self._disk_writes % 20 == 0)
				else:
					try:
						os.remove(tmp)
					except OSError:
						pass
				if trim:
					self._trim_disk()
			except Exception:
				pass
			finally:
				with self.lock:
					self._pending_disk.discard(path)

		try:
			writer.submit(work)
		except RuntimeError:
			# close() shut the pool down between the check and the submit:
			# the phrase simply is not kept on disk this time.
			with self.lock:
				self._pending_disk.discard(path)

	def _trim_disk(self):
		if not self.disk_dir or not os.path.isdir(self.disk_dir):
			return
		files = []
		total = 0
		for name in os.listdir(self.disk_dir):
			if not name.endswith(".zcache"):
				continue
			p = os.path.join(self.disk_dir, name)
			try:
				st = os.stat(p)
			except OSError:
				continue
			files.append((st.st_mtime, st.st_size, p))
			total += st.st_size
		if total <= self.max_disk_bytes:
			return
		files.sort()
		for _m, sz, p in files:
			if total <= self.max_disk_bytes:
				break
			try:
				os.remove(p)
				total -= sz
			except OSError:
				pass

	def has(self, key):
		with self.lock:
			return key in self.entries

	def get(self, key):
		to_write = None
		with self.lock:
			hit = self.entries.get(key)
			if hit is None and self.disk_dir:
				disk_hit = self._read_disk(key)
				if disk_hit is not None:
					data, lead = disk_hit
					self.entries[key] = hit = (data, lead)
					self.size += len(data)
					while self.size > self.MAX_BYTES and self.entries:
						gone, _lead = self.entries.popitem(last=False)[1]
						self.size -= len(gone)
			if hit is None:
				self.misses += 1
				return None
			self.entries.move_to_end(key)
			self.hits += 1
			if self.disk_dir:
				n = self._seen.pop(key, 0) + 1
				self._seen[key] = n
				while len(self._seen) > 256:
					self._seen.popitem(last=False)
				if n >= self.disk_admit_after and not os.path.isfile(self._disk_path(key)):
					to_write = hit
		if to_write is not None:
			self._write_disk_async(key, *to_write)
		return _CachedAudio(*hit)

	def put(self, key, audio, rate):
		_shape, type, ptr, count = audio.info()
		if type != FLOAT or not ptr or count <= 0 or count > rate * self.MAX_SECONDS:
			return
		data = ctypes.string_at(ptr, 4 * count)
		lead = getattr(audio, "lead_samples", 0)
		write_disk = False
		with self.lock:
			old = self.entries.pop(key, None)
			if old:
				self.size -= len(old[0])
			self.entries[key] = (data, lead)
			self.size += len(data)
			while self.size > self.MAX_BYTES and self.entries:
				gone, _lead = self.entries.popitem(last=False)[1]
				self.size -= len(gone)
			if self.disk_dir:
				n = self._seen.pop(key, 0) + 1
				self._seen[key] = n
				while len(self._seen) > 256:
					self._seen.popitem(last=False)
				write_disk = n >= self.disk_admit_after
		if write_disk:
			self._write_disk_async(key, data, lead)

	def forget(self, voice_key=None, disk=True):
		"""Drop a voice's phrases (every voice's when None). disk=False when the
		voice is only unloaded: its files stay for the next start."""
		disk_dir = getattr(self, "disk_dir", None) if disk else None
		with self.lock:
			if disk:
				self._forget_epoch += 1
			for k in [k for k in self.entries if voice_key is None or k[0] == voice_key]:
				self.size -= len(self.entries.pop(k)[0])
			if hasattr(self, "_seen"):
				for k in [k for k in self._seen if voice_key is None or k[0] == voice_key]:
					self._seen.pop(k, None)
		if disk_dir and os.path.isdir(disk_dir):
			prefix = None if voice_key is None else re.sub(r"[^A-Za-z0-9_.\-]", "_", str(voice_key)) + "-"
			for name in os.listdir(disk_dir):
				if name.endswith(".zcache") and (prefix is None or name.startswith(prefix)):
					try:
						os.remove(os.path.join(disk_dir, name))
					except OSError:
						pass

	def reopen(self):
		"""Natural voices were switched on again after close()."""
		with self.lock:
			self._closed = False

	def close(self):
		with self.lock:
			self._closed = True
			writer = self._disk_writer
			self._disk_writer = None
		if writer is not None:
			writer.shutdown(wait=True)


class Engine:
	"""Loaded voices (a few, least recently used out) and speech for one player."""

	KEEP = 4
	# eSpeak's own speech level at NVDA's default volume (tests/checkNatural.py measures both).
	TARGET_RMS = 0.15

	def __init__(self, dll, store):
		self.nv = _bind(dll)
		self.store = store
		self.voices = OrderedDict()
		self.lock = threading.RLock()
		# Serialises whole speak() calls: one voice's speaker/noise/busy state
		# must never be mutated under another call's render.
		self._speak_lock = threading.RLock()
		self.runtime_loaded = False
		self.busy = None
		self._pending_close = set()
		self._pending_all = False
		self._terminated = False
		cores = os.cpu_count() or 2
		self.threads = max(1, min(6 if cores >= 12 else 4, cores // 2))
		disk_cache = os.path.join(store.root, "phraseCache") if getattr(store, "root", None) else None
		self.cache = PhraseCache(disk_dir=disk_cache)
		self._pool = None
		self._sessions = {}

	def _open_session(self, nv, model, threads, optimized, fold):
		with self.lock:
			sessions = getattr(self, "_sessions", None)
			if sessions is None:
				sessions = self._sessions = {}
			skey = (os.path.realpath(optimized or model), bool(fold))
			entry = sessions.get(skey)
			if entry is not None:
				entry[1] += 1
				return _SessionHandle(entry[0], lambda k=skey: self._release_session(k))
			sess = Session(nv, model, threads, optimized, fold)
			sessions[skey] = [sess, 1]
			return _SessionHandle(sess, lambda k=skey: self._release_session(k))

	def _release_session(self, skey):
		with self.lock:
			entry = self._sessions.get(skey)
			if entry is None:
				return
			entry[1] -= 1
			if entry[1] <= 0:
				self._sessions.pop(skey, None)
				entry[0].close()

	@staticmethod
	def _session_id(voice):
		s = getattr(voice, "session", None)
		return id(getattr(s, "_real", s))

	def _distinct_models(self):
		return len({self._session_id(v) for v in self.voices.values()})

	def _shares_session(self, a, b):
		return self._session_id(a) == self._session_id(b)

	def _executor(self):
		with self.lock:
			pool = getattr(self, "_pool", None)
			if pool is None:
				pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="espeakAdvanced.render")
				self._pool = pool
			return pool

	def load_runtime(self):
		if self.runtime_loaded:
			return
		err = ctypes.create_string_buffer(_ERR)
		if self.nv.nv_ort_load(self.store.runtime, err, _ERR) == 0:
			self.runtime_loaded = True
			return
		# A truncated/corrupt DLL (crash mid-download, antivirus) would fail
		# every load forever: ensure_runtime fetches a damaged one again (and
		# keeps a sound one, or a PC that refuses it would download it each time).
		self.store.ensure_runtime()
		err = ctypes.create_string_buffer(_ERR)
		if self.nv.nv_ort_load(self.store.runtime, err, _ERR) != 0:
			raise NaturalError(err.value.decode("utf-8", "replace"))
		self.runtime_loaded = True

	def voice(self, key):
		with self.lock:
			if self._terminated:
				raise NaturalError("engine terminated")
			# Wanted again: an earlier unload that could not close it must
			# not close it now under its next speak().
			self._pending_close.discard(key)
			if key in self.voices:
				self.voices.move_to_end(key)
				return self.voices[key]
			self.load_runtime()
			config = Config(key, self.store.config_path(key))
			cls = KINDS.get(config.kind)
			if cls is None:
				raise NaturalError(f"{key}: voices of kind {config.kind} are not supported")
			if config.tashkeel and hasattr(self.store, "ensure_tashkeel"):
				try:
					self.store.ensure_tashkeel(key)
				except Exception:
					pass

			def files_fn(name, _k=key):
				if name == naturalText.Tashkeel.MODEL_FILE and hasattr(self.store, "optional_path"):
					return self.store.optional_path(_k, name)
				return self.store.path(_k, name)

			voice = cls(self.nv, config, files_fn, self.threads, opener=self._open_session)
			self.voices[key] = voice
			if self._terminated or getattr(self, "_pending_all", False) or key in self._pending_close:
				# A terminating unload timed out while this load ran: the
				# load must not speak, and its session must not leak.
				self.voices.pop(key)
				voice.close()
				self.cache.forget(key, disk=False)
				raise NaturalError("engine terminated")
			# Least recently used distinct model out, never the one speaking or one sharing its session.
			busy_voice = self.voices.get(self.busy) if self.busy else None
			for old in [k for k in self.voices if k not in (key, self.busy)]:
				if self._distinct_models() <= self.KEEP:
					break
				candidate = self.voices[old]
				if self._shares_session(candidate, voice) or (busy_voice and self._shares_session(candidate, busy_voice)):
					continue
				self.voices.pop(old).close()
				self.cache.forget(old, disk=False)
			return voice

	def unload(self, key=None, terminating=False):
		"""Close key's voice (all voices when None). False when it is still
		open: speaking now, or the lock stayed taken by a load.

		terminating: the driver is going away or natural voices are being
		turned off; only then may a timed-out wait stop the whole engine."""
		# Bounded wait: terminate() runs on NVDA's main thread while a
		# preload may hold the lock for a whole session open. On timeout
		# while terminating, mark terminated instead of hanging the UI:
		# in-flight loads then fail fast in voice(), and loaded voices close
		# when the lock frees (next speak() finally, or a later unload).
		# A panel delete never terminates the engine: the voices it does
		# not delete keep speaking.
		if not self.lock.acquire(timeout=2):
			# Never touch self.voices/_pending_close without the lock: the
			# loader may be mutating them right now. A plain flag is atomic;
			# _close_pending_locked() acts on it once the lock frees, and
			# voice() rechecks it after every load.
			if terminating:
				self._terminated = True
				self._pending_all = True
			return False
		try:
			closed = True
			for k in [k for k in ([key] if key else list(self.voices))]:
				if k == self.busy:
					# Speaking now: close when its speak() unwinds (see
					# _close_pending in speak), or terminate leaks it.
					self._pending_close.add(k)
					closed = False
					continue
				v = self.voices.pop(k, None)
				if v:
					v.close()
				self.cache.forget(k, disk=not terminating)
			self._close_pending_locked()
			if terminating:
				if getattr(self, "_pool", None) is not None:
					self._pool.shutdown(wait=False)
					self._pool = None
				if getattr(self, "cache", None) is not None and hasattr(self.cache, "close"):
					self.cache.close()
			return closed
		finally:
			self.lock.release()

	def _close_pending_locked(self):
		for k in [k for k in self._pending_close if k != self.busy]:
			self._pending_close.discard(k)
			v = self.voices.pop(k, None)
			if v:
				v.close()
			self.cache.forget(k, disk=False)
		if getattr(self, "_pending_all", False) and getattr(self, "busy", None) is None:
			self._pending_all = False
			for k in list(self.voices):
				v = self.voices.pop(k)
				v.close()
				self.cache.forget(k, disk=False)

	def revive(self):
		"""Undo a timed-out terminating unload so natural voices can speak again."""
		with self.lock:
			self._terminated = False
			self._pending_all = False
			self.cache.reopen()

	def stop(self):
		self.nv.nv_stop()

	def speak(self, key, text, out_rate, speed, pitch, volume, feed, stopped, noise=(1.0, 1.0), speaker=None,
			continuation=False, pause_scale=100):
		"""Render text with a voice, feeding 16-bit PCM at out_rate to feed(bytes).

		speed: 1 = the voice's normal pace (eSpeak's 175 words a minute); the
		model does what it can and libsonic the rest, with pitch and volume.
		noise: the speaking style's noise multipliers; speaker: a multi-speaker
		voice's chosen speaker (None: the voice's default).
		"""
		with self._speak_lock:
			mark_speaking = getattr(self.nv, "nv_speaking", None)
			with self.lock:
				voice = self.voice(key)
				self.busy = key
			try:
				# From here to the end a stop also covers runs not started yet;
				# one that came earlier, or while the voice loaded, shows in stopped().
				if mark_speaking is not None:
					mark_speaking(1)
				if stopped():
					raise Stopped()
				with self.lock:
					voice.noise = tuple(noise)
					c = voice.config
					num = c.num_speakers if isinstance(c.num_speakers, int) else 1
					c.speaker = speaker if isinstance(speaker, int) and 0 <= speaker < max(1, num) else c.default_speaker
				self._speak(voice, text, out_rate, speed, pitch, volume, feed, stopped,
					continuation=continuation, pause_scale=pause_scale)
			finally:
				if mark_speaking is not None:
					mark_speaking(0)
				with self.lock:
					self.busy = None
					self._close_pending_locked()

	def _speak(self, voice, text, out_rate, speed, pitch, volume, feed, stopped,
			continuation=False, pause_scale=100):
		rate = voice.config.sample_rate
		asked_speed = 1.0 if (voice.config.normal_speed_short_input and speed > 1.0 and len(text.split()) <= 4) else speed
		eff_speed = voice.target_speed(asked_speed)
		model_speed = voice.clamp_model_speed(eff_speed)
		nv = self.nv
		buf = (c_short * 8192)()
		ps = max(0.25, min(4.0, (pause_scale or 100) / 100.0))
		spd_div = max(1.0, eff_speed)
		pause_sentence = bytes(2 * int(out_rate * 0.30 * ps / spd_div))
		pause_clause = bytes(2 * int(out_rate * 0.08 * ps / spd_div))
		trim_speech = getattr(nv, "nv_trim_speech", None)
		cut_pauses = getattr(nv, "nv_cut_pauses", None)

		def audio_span(tensor, count_override=None):
			_shape, _type, ptr, count = tensor.info()
			if count_override is not None:
				count = min(count, count_override)
			# A bogus durations tensor must never trim real speech away: the
			# lead-in is at most half a second, and never most of the chunk.
			lead = min(getattr(tensor, "lead_samples", 0) or 0, count, rate // 2)
			if lead >= count:
				lead = 0
			return ptr + 4 * lead, count - lead, lead

		def push(tensor, flush, trim, count_override=None, trim_start=True, trim_end=True):
			"""Float audio through libsonic to the player; None just flushes."""
			ptr, start, end = None, c_int(0), c_int(0)
			if tensor is not None:
				ptr, count, lead = audio_span(tensor, count_override)
				end.value = count
				if trim and (trim_start or trim_end):
					ts, te = c_int(0), c_int(count)
					if trim_speech is not None:
						trim_speech(ptr, count, rate, int(voice.config.hissy), byref(ts), byref(te))
					else:
						nv.nv_trim(ptr, count, 0.004, rate // 100, byref(ts), byref(te))
					if trim_start:
						start.value = ts.value
					if trim_end:
						end.value = te.value
				s, e = start.value, end.value
				if e > s and ((trim_start and (s > 0 or lead > 0)) or (trim_end and e < count)):
					_fade_edges(
						ptr, s, e, rate,
						fade_in=bool(trim_start and (s > 0 or lead > 0)),
						fade_out=bool(trim_end and e < count),
						hissy_start=bool(trim_start and s > 0 and voice.config.hissy),
					)
			n = end.value - start.value
			got = nv.nv_sonic_process(sonic, ptr + 4 * start.value if n > 0 else None, max(n, 0), int(flush),
				buf, len(buf))
			while got > 0:
				# A cancel stops NVDA's player; feeding it again would start it
				# again, so the rest of a chunk would still be heard after Control.
				if stopped():
					raise Stopped()
				feed(bytes(memoryview(buf).cast("B")[: 2 * got]))
				got = nv.nv_sonic_process(sonic, None, 0, 0, buf, len(buf))

		def gain(tensor, count_override=None):
			"""The voice's speech brought to one level within ±3 dB, gently soft-limiting peaks."""
			ptr, count, _lead = audio_span(tensor, count_override)
			rms, peak = c_float(), c_float()
			nv.nv_level(ptr, count, byref(rms), byref(peak))
			if rms.value > 1e-4:
				cur = voice.level
				voice.level = rms.value if cur is None else 0.7 * cur + 0.3 * rms.value
			level = voice.level or self.TARGET_RMS
			if rms.value > 1e-4:
				# Clamp within ±3 dB of this chunk's own speech level (PiperAudio.passageLevel).
				level = max(rms.value * 0.7071, min(rms.value * 1.4142, level))
			g = max(0.3, min(12.0, self.TARGET_RMS / level))
			if peak.value > 0 and g * peak.value > 0.97:
				_soft_limit(ptr, count, g)
			return g

		def piece_gain(tensor, count_override=None):
			"""Gain for one streamed piece: the voice's long-term level only.

			Per-piece normalisation to the piece's own RMS makes adjacent
			pieces jump by up to ~6 dB at the join (and amplifies a quiet
			pause-dominated piece's hiss); pieces under a second also do not
			drag the running level. Replays use the whole-chunk gain, so
			first hearing and replay now agree on the long-term level."""
			ptr, count, _lead = audio_span(tensor, count_override)
			rms, peak = c_float(), c_float()
			nv.nv_level(ptr, count, byref(rms), byref(peak))
			if rms.value > 1e-4 and count >= rate:
				cur = voice.level
				voice.level = rms.value if cur is None else 0.7 * cur + 0.3 * rms.value
			# No level known yet: this piece's own, never "already loud enough".
			level = voice.level or (rms.value if rms.value > 1e-4 else self.TARGET_RMS)
			g = max(0.3, min(12.0, self.TARGET_RMS / level))
			if peak.value > 0 and g * peak.value > 0.97:
				_soft_limit(ptr, count, g)
			return g

		speaker = getattr(voice.config, "speaker", 0)
		noise_key = voice.noise if getattr(voice, "uses_noise", False) else (1.0, 1.0)
		can_cont = (continuation and isinstance(voice, (TinyVocaVoice, PocketVoice))
			and not text.rstrip().endswith((".", "!", "?", "…", ";", ":")))

		def render_cached(chunk, end_mark="."):
			ck = chunk_key(chunk, end_mark)
			audio = self.cache.get(ck)
			if audio is None:
				audio = voice.render(chunk, model_speed, end_mark=end_mark) if end_mark != "." else voice.render(chunk, model_speed)
				if audio is not None:
					self.cache.put(ck, audio, rate)
			return audio

		# The model file's stamp: part of every cache key, so retrained model
		# bytes under the same voice key never replay the old voice's audio.
		stamp = getattr(voice, "model_stamp", None)
		if stamp is None:
			try:
				st = os.stat(voice.files("model.onnx"))
				stamp = (st.st_size, st.st_mtime_ns)
			except Exception:
				stamp = (0, 0)
			voice.model_stamp = stamp

		def chunk_key(chunk, end_mark):
			return (voice.config.key, stamp, speaker, round(model_speed, 3), noise_key,
				chunk if end_mark == "." else chunk + "\0" + end_mark)

		pending = None
		# Opened here, inside the try's protection: the finally below closes
		# it on every path, and nothing between open and try can leak it.
		sonic = nv.nv_sonic_open(rate, eff_speed / model_speed, pitch, rate / out_rate, volume)
		if not sonic:
			raise NaturalError("libsonic stream open failed")
		try:
			# Inside the try: a cancel during learning must still close the
			# sonic stream opened above.
			if voice.pocket and voice.level is None:
				self._learn_pocket_level(voice, stopped)
			chunks = voice.chunks(text, eff_speed) if voice.pocket else voice.chunks(text)
			n_chunks = len(chunks)
			for idx, (chunk, ends) in enumerate(chunks):
				if stopped():
					raise Stopped()
				# A clause piece that does not end the sentence keeps its
				# comma: Pocket/TinyVoca would otherwise land every clause
				# join with sentence-final intonation.
				if idx == n_chunks - 1:
					end_mark = "," if can_cont else "."
				else:
					end_mark = "." if ends else ","
				# Only TinyVoca's render takes an end mark (its ids add the
				# closing token); Piper/Kitten chunks already carry their
				# clause punctuation in the IPA/text itself.
				mark = end_mark if isinstance(voice, TinyVocaVoice) else "."
				if voice.pocket:
					g_pocket = max(0.3, min(30.0, self.TARGET_RMS / (voice.level or self.TARGET_RMS)))
					nv.nv_sonic_volume(sonic, volume * g_pocket)

					def emit_pocket(tensor, first, g_p=g_pocket):
						p_ptr, p_cnt, _p_lead = audio_span(tensor)
						rms, peak = c_float(), c_float()
						nv.nv_level(p_ptr, p_cnt, byref(rms), byref(peak))
						if peak.value > 0 and g_p * peak.value > 0.97:
							_soft_limit(p_ptr, p_cnt, g_p)
						push(tensor, False, False)

					if end_mark != ".":
						voice.render_stream(chunk, emit_pocket, stopped, end_mark=end_mark)
					else:
						voice.render_stream(chunk, emit_pocket, stopped)
					push(None, True, False)
				else:
					ck = chunk_key(chunk, mark)
					if pending is not None:
						audio = pending.result()
						pending = None
					elif getattr(voice, "split", False) and not self.cache.has(ck):
						def emit_piece(piece_t, first, last):
							p_ptr, p_cnt, _p_lead = audio_span(piece_t)
							if voice.config.hissy:
								nv.nv_treble_cut(p_ptr, p_cnt, rate)
							eff_p = None
							if getattr(voice, "uses_noise", False) and cut_pauses is not None:
								mp_ms = max(120, round(250 * ps / spd_div))
								comp = cut_pauses(p_ptr, p_cnt, rate, mp_ms)
								if comp < p_cnt:
									eff_p = comp
							# A phrase in one piece is levelled as its replay from the cache is.
							level_of = gain if first and last else piece_gain
							nv.nv_sonic_volume(sonic, volume * level_of(piece_t, eff_p))
							push(piece_t, last, first or last, eff_p, trim_start=first, trim_end=last)

						whole = voice.render_pieces(chunk, model_speed, eff_speed / model_speed, emit_piece, stopped)
						if whole is not None:
							self.cache.put(ck, whole, rate)
						audio = None
					else:
						audio = render_cached(chunk, mark)
					if idx + 1 < n_chunks and not stopped() and not getattr(voice, "split", False):
						nxt = chunks[idx + 1][0]
						nxt_mark = "," if (can_cont and idx + 1 == n_chunks - 1) else ("." if chunks[idx + 1][1] else ",")
						if not isinstance(voice, TinyVocaVoice):
							nxt_mark = "."
						nxt_key = chunk_key(nxt, nxt_mark)
						if not self.cache.has(nxt_key):
							def _prefetch(_chunk=nxt, _mark=nxt_mark):
								# A cancel that landed before this starts must
								# not render a whole chunk nobody will hear.
								if stopped():
									return None
								return render_cached(_chunk, _mark)
							pending = self._executor().submit(_prefetch)
					if audio is not None:
						ptr, count, _lead = audio_span(audio)
						if voice.config.hissy:
							nv.nv_treble_cut(ptr, count, rate)
						eff_count = None
						if getattr(voice, "uses_noise", False) and cut_pauses is not None:
							max_pause_ms = max(120, round(250 * ps / spd_div))
							compacted = cut_pauses(ptr, count, rate, max_pause_ms)
							if compacted < count:
								eff_count = compacted
						nv.nv_sonic_volume(sonic, volume * gain(audio, eff_count))
						push(audio, True, True, eff_count)
				if idx < n_chunks - 1 and not stopped():
					gap = pause_sentence if ends else pause_clause
					if gap:
						feed(gap)
		finally:
			if pending is not None:
				pending.cancel()
				if stopped() and not pending.done():
					# Terminate a render already running (with the native
					# pending-terminate flag it cannot be missed); a queued
					# prefetch was cancelled above and checks stopped() first.
					self.stop()
				try:
					pending.result()
				except Exception:
					pass
			nv.nv_sonic_close(sonic)

	def _learn_pocket_level(self, voice, stopped=lambda: False):
		"""Pocket streams from its first frames, so its level is learnt once from a sentence."""
		path = voice.files("model.onnx") + f".{voice.config.key}.speech-level"
		try:
			with open(path) as f:
				voice.level = float(f.read())
				return
		except (OSError, ValueError):
			pass
		total, count = 0.0, 0

		def emit(tensor, first):
			nonlocal total, count
			_s, _t, ptr, n = tensor.info()
			rms, peak = c_float(), c_float()
			self.nv.nv_level(ptr, n, byref(rms), byref(peak))
			total += rms.value ** 2 * n
			count += n

		voice.render_stream("This is how my voice sounds when I read a sentence.", emit, stopped)
		if stopped():
			raise Stopped()
		voice.level = max(1e-4, (total / count) ** 0.5) if count else self.TARGET_RMS
		try:
			with open(path, "w") as f:
				f.write(repr(voice.level))
		except OSError:
			pass


# Language runs: which language each piece of text is in, by its script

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
