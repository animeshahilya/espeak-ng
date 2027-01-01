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
from concurrent.futures import Future, ThreadPoolExecutor
from concurrent.futures import TimeoutError as FutureTimeout
from ctypes import POINTER, byref, c_char_p, c_double, c_float, c_int, c_int64, c_longlong, c_short, c_void_p, c_wchar_p

try:
	from . import naturalSplit, naturalText
	from .naturalCache import FLOAT, CachedAudio, PhraseCache
	from .naturalRuns import digit_runs, family, script_runs  # noqa: F401 (used through this module)
except ImportError:  # run outside NVDA (tests)
	import naturalSplit
	import naturalText
	from naturalCache import FLOAT, CachedAudio, PhraseCache
	from naturalRuns import digit_runs, family, script_runs  # noqa: F401

phrase_pauses = naturalText.phrase_pauses
separate_indic_sentences = naturalText.separate_indic_sentences

INT64 = 7  # and naturalCache.FLOAT: ONNX Runtime's numbers for the types
_ERR = 512
RECORD_SEP, FIELD_SEP = "\x1e", "\x1f"


class NaturalError(Exception):
	pass


class Stopped(Exception):
	pass


class NotLoaded(Exception):
	"""A voice is still loading; what it should say cannot wait for it."""


def _load_cpp_library():
	"""Load the Visual C++ files ONNX Runtime is linked to. NVDA ships all but msvcp140_1.dll, which
	Windows has only once some program installed it: the add-on's copy then. Loaded, they are found by name."""
	for name in ("msvcp140.dll", "vcruntime140.dll", "vcruntime140_1.dll", "msvcp140_1.dll"):
		for path in (name, os.path.join(os.path.dirname(os.path.abspath(__file__)), "x64", name)):
			try:
				ctypes.WinDLL(path)
				break
			except OSError:
				pass  # nv_ort_load says what is missing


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
		"nv_japanese_kana": (c_void_p, [c_char_p, c_char_p]),
		"nv_free": (None, [c_void_p]),
		"nv_level": (None, [c_void_p, c_int, POINTER(c_float), POINTER(c_float)]),
		"nv_sonic_open": (c_void_p, [c_int, c_float, c_float, c_float, c_float]),
		"nv_sonic_process": (c_int, [c_void_p, c_void_p, c_int, c_int, c_void_p, c_int]),
		"nv_sonic_close": (None, [c_void_p]),
		"nv_sonic_volume": (None, [c_void_p, c_float]),
		"nv_treble_cut": (None, [c_void_p, c_int, c_int, POINTER(c_double)]),
		"nv_voice_tone": (None, [c_void_p, c_int, c_int, POINTER(c_float), c_float, POINTER(c_double)]),
		"nv_limit": (None, [c_void_p, c_int, c_float]),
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
	for name, (res, args) in sig.items():
		f = getattr(dll, name)
		f.restype, f.argtypes = res, args
	opt_argmax = getattr(dll, "nv_argmax_rows", None)
	if opt_argmax is not None:
		opt_argmax.restype, opt_argmax.argtypes = c_int, [c_void_p, c_int, c_int, POINTER(c_int)]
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
		self.key, self.path = key, path
		self.kind = c.get("phoneme_type", "espeak")
		audio = c.get("audio") or {}
		self.sample_rate = audio.get("sample_rate", 22050)
		self.hop_length = audio.get("hop_length", 256)
		self.espeak_voice = (c.get("espeak") or {}).get("voice")
		if self.espeak_voice == "en-gb":
			self.espeak_voice = "en"  # British English's name in eSpeak, which refuses "en-gb": no speech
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
		self.word_stress = tv.get("word_stress")  # Belarusian: WordStress
		self.voice_reader = tv.get("reader")  # Korean "hangul", Chinese "pinyin", "kazakh": hangulPinyin.c in place of eSpeak's IPA
		self.pitch_offset = float(tv.get("pitch_offset", 0.0))  # Tiny Vanya's per-token pitch
		self.dictionary = "japanese.dic" if "japanese.dic" in (tv.get("files") or {}) else None  # reads kanji (japanese.c)
		self.indic = tv.get("indic")  # RL10x Indic model's front end (TinyIndic.java)
		# As TinyVoca.java: a config's own list, even empty, replaces English's
		self.fallback = tv["fallback"] if isinstance(tv.get("fallback"), dict) else _TINY_VOCA_FALLBACK
		self.hissy = key in _HISSY
		self.final_stop = key in _FINAL_STOP or bool(c.get("final_stop"))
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
_HARD_SENTENCE_MARKS = "\n।॥꯫。！？؟"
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


def _with_comma(piece):
	"""A piece that ends mid-sentence, so that the voice does not end it like one."""
	ended = piece[-1] in (_CLAUSE_MARKS + _SOFT_SENTENCE_MARKS + _HARD_SENTENCE_MARKS + _CLOSERS)
	return piece if ended else piece + ","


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
				out.append((head, True) if head_end == len(s) else (_with_comma(head), False))
			rest = s[head_end:].strip()
			if rest:
				pieces = _split_sentence_budget(rest, later)
				out.extend((_with_comma(p), False) for p in pieces[:-1])
				cur = [pieces[-1]]
			continue
		if cur:
			out.append((" ".join(cur), True))
		pieces = _split_sentence_budget(s, later if out else first)
		out.extend((_with_comma(p), False) for p in pieces[:-1])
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


def kana(nv, dictionary, text):
	"""Japanese text as kana for eSpeak, which knows no kanji (japanese.c); as it is when that fails."""
	ptr = nv.nv_japanese_kana(dictionary.encode("utf-8"), text.encode("utf-8", "ignore"))
	if not ptr:
		return text
	try:
		pieces = ctypes.string_at(ptr).decode("utf-8", "replace")
	finally:
		nv.nv_free(ptr)
	return "".join(piece.partition(FIELD_SEP)[2] for piece in pieces.split(RECORD_SEP)) or text


def _phonemize(nv, voice, text, tie=0):
	"""eSpeak's records for the text, as they come from natural.c; "" when it cannot."""
	ptr = nv.nv_phonemize(voice.encode(), text.encode("utf-8", "ignore"), tie)
	if not ptr:
		return ""
	try:
		return ctypes.string_at(ptr).decode("utf-8", "replace")
	finally:
		nv.nv_free(ptr)


def _phonemize_word_fn(nv, voice):
	def word_ipa(w):
		parts = []
		for rec in _phonemize(nv, voice or "lt", w).split(RECORD_SEP) if w else ():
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


def phoneme_chunks(nv, voice, text, first=60, later=220, cap=0, tie=0, clause_transform=None, sounds_transform=None):
	"""eSpeak's clauses, grouped into model runs: sentences, cut at clause ends past a budget.
	clause_transform(text, ends) gives a clause's sounds itself, sounds_transform(sounds, text) changes eSpeak's."""
	raw = doubled_stops(voice, _phonemize(nv, voice or "en", text, tie))
	records = [f for f in (r.split(FIELD_SEP) for r in raw.split(RECORD_SEP)) if len(f) >= 4]
	texts = None
	if clause_transform is not None or sounds_transform is not None:
		try:
			texts = _clause_texts(records, text)
		except ValueError:
			pass
	clauses = []
	for i, fields in enumerate(records):
		ends, clause = fields[0] == "S", fields[3]
		if texts is not None:
			try:
				clause = clause_transform(texts[i], ends) if clause_transform is not None else sounds_transform(clause, texts[i])
			except Exception:
				pass
		clauses.append((clause, ends))
	return group_clauses(clauses, first, later, cap)


def group_clauses(clauses, first, later, cap):
	"""(sounds, ends a sentence) grouped into model runs."""
	chunks, ipa = [], ""
	for clause, ends in clauses:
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


@contextlib.contextmanager
def _temporary(*paths):
	"""Files that are gone again after the block, however it ends."""
	try:
		yield
	finally:
		for path in paths:
			with contextlib.suppress(OSError):
				os.remove(path)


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
	uses_style = False  # its sound depends on the speaking style (self.noise)
	split = False  # its model is in two halves, so a long chunk can be decoded in pieces
	takes_end_mark = False  # render() adds the mark a chunk's reading closes with
	session = None
	pace = None  # seconds a character of a chunk takes to render, on the slow side of what was measured
	unpacks_below = 0  # bytes: smaller models get their INT8 weights unpacked once, not on every run
	_opener = Session
	_stamp = None
	_NON_SPEECH_KEYS = ("^", "$", "<sp>", "_", " ", ",", ".", "?", "!", ";", ":", "—", "…", '"', "“", "”", "(", ")",
		# Letter voices' own marks (Indic, Arabic, CJK) and quotes.
		"'", "‘", "’", "-", "–", "।", "॥", "،", "؛", "؟", "۔", "。", "¿", "¡")

	def __init__(self, nv, config, files, threads, opener=Session):
		self.nv, self.config, self.files = nv, config, files
		self._opener = opener
		self.levels = {}  # speaker id -> running RMS of that speaker's speech
		# Speaking style: multipliers of the voice's noise_scale and noise_w (Android's
		# piper_style: steady 0.5/0.5, natural 1/1, lively 1.3/1.25). VITS voices take them
		# as they are, tiny-voca turns them into a pitch range.
		self.noise = (1.0, 1.0)
		try:
			self.load(threads)
			# ONNX Runtime prepares a graph on its first run: not on the first phrase.
			with contextlib.suppress(Exception):
				self.warm_up()
		except BaseException:
			# A failed construction must not leak the opened session (its
			# shared-session refcount would never come back down).
			self.close()
			raise

	@property
	def level(self):
		return self.levels.get(self.config.speaker)

	@level.setter
	def level(self, value):
		self.levels[self.config.speaker] = value

	def stamp(self):
		"""The size and time of the model and its config: in every phrase cache key, so an
		updated voice under the same key never replays what its old files said."""
		if self._stamp is None:
			try:
				files = [os.stat(p) for p in (self.files("model.onnx"), self.config.path)]
				self._stamp = tuple(n for st in files for n in (st.st_size, st.st_mtime_ns))
			except Exception:
				self._stamp = (0, 0)
		return self._stamp

	def load(self, threads):
		"""Open the voice's models and whatever else its render() needs."""
		self.session = self.open(self.files("model.onnx"), threads)

	def open(self, path, threads):
		if not self.unpacks_below or os.path.getsize(path) >= self.unpacks_below:
			return self._opener(self.nv, path, threads, optimized_copy(path), False)
		# Straight from the model, with no saved copy: ONNX Runtime folds weights only in a
		# model of its original format, and a folded copy took 67 MB of disk to save 0.1 s.
		for old in glob.glob(glob.escape(path) + ".*.ort"):
			with contextlib.suppress(OSError):
				os.remove(old)
		return self._opener(self.nv, path, threads, None, True)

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
		tok = self._warmup_token()
		if tok is not None:
			self.render(tok, 1.0)

	def close(self):
		if self.session is not None:
			self.session.close()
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


class _Encoded:
	"""What a split model's encoder made of a chunk. Holds the outputs, which own the memory."""

	def __init__(self, outs, decoder_inputs, durations):
		self.latents = outs[decoder_inputs[0]]
		self.latents_name = decoder_inputs[0]
		self.conditioning = {name: outs[name] for name in decoder_inputs[1:]}
		self.durations = durations  # frames of each input id, or None
		shape, type, self.ptr, count = self.latents.info()
		self.usable = type == FLOAT and bool(self.ptr) and count > 0 and len(shape) >= 3
		self.channels, self.frames = (int(shape[-2]), int(shape[-1])) if self.usable else (0, 0)

	def slice(self, nv, start, end):
		"""The latents of frames start..end, as the decoder's input."""
		if start == 0 and end == self.frames:
			return self.latents
		span = end - start
		part = (c_float * (self.channels * span))()
		for ch in range(self.channels):
			ctypes.memmove(ctypes.addressof(part) + 4 * ch * span, self.ptr + 4 * (ch * self.frames + start), 4 * span)
		return Tensor.make(nv, FLOAT, part, [1, self.channels, span])


class PiperVoice(Voice):
	uses_noise = uses_style = True
	decoder = None  # the second half of a split model
	tashkeel = None
	_lt = None
	_spell = None
	decode_speed = 0.0
	_DECODE_OVERLAP = 12
	_FIRST_PIECE_S = 0.3
	_MIN_PIECE_S = 1.0
	_DECODE_SPEED_MARGIN = 0.7

	@property
	def split(self):
		return self.decoder is not None

	def load(self, threads):
		config = self.config
		if config.reads_letters:
			self._spell = naturalText.number_words(config.family)
		self._open_model(self.files("model.onnx"), threads)
		if config.tashkeel:
			with contextlib.suppress(Exception):  # optional: without it the text is read unmarked
				path = self.files(naturalText.Tashkeel.MODEL_FILE)
				if path and os.path.isfile(path):
					self.tashkeel = naturalText.Tashkeel(self.nv, path)
		if config.kind == "lithuanian":
			self._lt = naturalText.LithuanianPhonemes.shared()
		if self.split:
			# A split whose boundary tensor types the decoder graph declares
			# wrong loads fine and then fails every render: try it once, and
			# fall back to the whole model.
			try:
				self._run_ids(self.ids("a"), 1.0)
			except Stopped:
				pass  # speech was stopped meanwhile: says nothing about the split
			except Exception:
				self._close("decoder", "session")
				self.session = self.open(self.files("model.onnx"), threads)

	def _open_model(self, path, threads):
		"""Open the model in two halves where it can be split, else whole, with
		its durations as a second output where it has them."""
		if os.path.isfile(path) and not path.endswith(".ort") and os.path.getsize(path) > 0:
			enc, dec = (f"{path}.{ORT_TAG}.{half}" for half in ("enc", "dec"))
			if os.path.isfile(enc + ".ort") and os.path.isfile(dec + ".ort") and \
					self._open_halves(threads, (enc + ".ort", None), (dec + ".ort", None)):
				return
			with _temporary(enc + ".tmp", dec + ".tmp"):
				if naturalSplit.split_vits(path, enc + ".tmp", dec + ".tmp") and \
						self._open_halves(threads, (enc + ".tmp", enc + ".ort"), (dec + ".tmp", dec + ".ort")):
					with contextlib.suppress(OSError):
						os.remove(optimized_copy(path))  # the whole copy, from before the split
					return
			whole = optimized_copy(path)
			aligned = f"{path}.{ORT_TAG}.aligned.tmp"
			if not os.path.isfile(whole):
				with _temporary(aligned), contextlib.suppress(Exception):
					if naturalSplit.add_duration_output(path, aligned):
						self.session = self._opener(self.nv, aligned, threads, whole, False)
						return
		self.session = self.open(path, threads)

	def _open_halves(self, threads, encoder, decoder):
		"""Open both (model, where its optimized copy goes) halves, or neither."""
		try:
			self.session = self._opener(self.nv, encoder[0], threads, encoder[1], False)
			self.decoder = self._opener(self.nv, decoder[0], threads, decoder[1], False)
			return True
		except Exception:
			self._close("decoder", "session")
			return False

	def _close(self, *names):
		for name in names:
			opened = getattr(self, name)
			if opened is not None:
				with contextlib.suppress(Exception):
					opened.close()
				setattr(self, name, None)

	def close(self):
		self._close("tashkeel", "decoder", "session")

	def warm_up(self):
		ids, tok = self.config.ids, self._warmup_token()
		pad, bos, eos = ids.get("_"), ids.get("^"), ids.get("$")
		if pad and tok and (bos and eos or self.config.reads_letters):  # Ninada's letters have no start and end marks
			sound = ids[tok][0]
			self._run_ids([*(bos or [])[:1], pad[0], sound, pad[0], sound, pad[0], *(eos or [])[:1]], 1.0)

	def chunks(self, text, model_speed=1.0):
		c = self.config
		if not c.reads_letters:
			if self.tashkeel is not None:
				text = self.tashkeel.apply(text)
			transform = None
			if self._lt is not None:
				word_ipa = _phonemize_word_fn(self.nv, c.espeak_voice or "lt")
				transform = lambda clause, ends: self._lt.sentence(clause, word_ipa)  # noqa: E731
			out = phoneme_chunks(self.nv, c.espeak_voice, text, clause_transform=transform)
			if c.final_stop:
				# A closing "." on chunks that end a sentence only (Android's
				# rule): tokens() used to add one to EVERY chunk, giving long
				# sentences a falling full stop at each 60/220-phoneme cut.
				out = [(ipa + "." if ends and ipa.rstrip()[-1:] not in ".!?,;:" else ipa, ends)
					for ipa, ends in out]
			return out
		out = []
		for sentence in text_sentences(text):
			if self._spell is not None:
				sentence = self._spell(sentence)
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

	def _decode(self, enc, from_f, to_f):
		"""Frames from_f..to_f as float samples, decoded with a little of what is around them."""
		start = max(0, from_f - self._DECODE_OVERLAP)
		end = min(enc.frames, to_f + self._DECODE_OVERLAP)
		span = end - start
		if span <= 0:
			return b""
		feeds = {enc.latents_name: enc.slice(self.nv, start, end), **enc.conditioning}
		t0 = time.perf_counter()
		out = self.decoder.outputs[0]
		audio = self.decoder.run(feeds, [out])[out]
		_shape, _type, ptr, count = audio.info()
		speed = count / self.config.sample_rate / max(1e-6, time.perf_counter() - t0)
		self.decode_speed = speed if self.decode_speed == 0.0 else 0.7 * self.decode_speed + 0.3 * speed
		hop = max(1, count // span)
		first = max(0, min(count, (from_f - start) * hop))
		last = max(first, count - (end - to_f) * hop)
		return ctypes.string_at(ptr + 4 * first, 4 * (last - first))

	def _encode(self, ids, model_speed):
		"""The encoder half's output for ids, or None when there is nothing to decode."""
		outs = self.session.run(self._vits_feeds(ids, model_speed), self.session.outputs)
		durations = _durations(outs[self.session.outputs[-1]], len(ids)) if self._has_durations else None
		enc = _Encoded(outs, self.decoder.inputs, durations)
		return enc if enc.usable else None

	@property
	def _has_durations(self):
		"""Whether the model also gives how long each input id lasts, as its last output."""
		return len(self.session.outputs) > (len(self.decoder.inputs) if self.split else 1)

	def _inputs(self, chunk):
		"""(ids, where each word starts in them, how many lead-in blanks they open with); no ids: nothing to say."""
		c = self.config
		word_starts = []
		ids = self.ids(chunk, word_starts)
		if len(ids) < 4 or not self._has_speech(ids):
			return None, [], 0
		pad = c.ids.get("_")
		# Lead-in blanks are cut from the audio again by the durations: without
		# them the garble the lead-in exists to hide would be spoken.
		if c.reads_letters and c.sample_rate == 22050 and c.lead_in and self._has_durations and pad and len(pad) == 1:
			return ids[:1] + pad * _LEAD_IN + ids[1:], [at + _LEAD_IN for at in word_starts], _LEAD_IN
		return ids, word_starts, 0

	def render_pieces(self, chunk, model_speed, residual_speed, emit, stopped):
		"""Encode once and decode word-aligned pieces, so long chunks start speaking
		sooner: emit(audio, is first, is last) for each. Returns the whole audio."""
		ids, word_starts, lead = self._inputs(chunk)
		enc = self._encode(ids, model_speed) if ids else None
		if enc is None:
			return None
		lead_frames = min(enc.frames, _lead_frames(enc.durations, lead))
		spans = self._piece_spans(word_starts, enc.durations, lead_frames, enc.frames,
			self.decode_speed / max(1.0, residual_speed))
		parts = []
		for i, (start, end) in enumerate(spans):
			if stopped():
				raise Stopped()
			pcm = self._decode(enc, start, end)
			if pcm:
				parts.append(pcm)
				emit(CachedAudio(pcm, 0), i == 0, i == len(spans) - 1)
		return CachedAudio(b"".join(parts), 0) if parts else None

	def render(self, chunk, model_speed):
		ids, _word_starts, lead = self._inputs(chunk)
		return self._run_ids(ids, model_speed, lead) if ids else None

	def _run_ids(self, ids, model_speed, lead=0):
		if self.split:
			enc = self._encode(ids, model_speed)
			if enc is None:
				return None
			audio, durations = CachedAudio(self._decode(enc, 0, enc.frames), 0), enc.durations
		else:
			outs = self.session.run(self._vits_feeds(ids, model_speed), self.session.outputs[: 2 if lead else 1])
			audio = self.audio_output(outs)
			durations = _durations(outs[self.session.outputs[1]], len(ids)) if lead else None
		audio.lead_samples = _lead_frames(durations, lead) * self.config.hop_length
		return audio


def _durations(tensor, n_ids):
	"""Frames of each input id, or None: only a tensor of one float per id may be
	read as durations, as anything else would trim real speech."""
	_shape, type, ptr, count = tensor.info()
	return list((c_float * count).from_address(ptr)) if type == FLOAT and ptr and count == n_ids else None


def _lead_frames(durations, lead):
	return sum(round(d) for d in durations[: lead + 1]) if lead and durations else 0


def slow_above_normal(speed):
	"""TinyIndic.pace: up to 11% slower from 2x up, for voices that keep the asked rate."""
	return speed * (1 - 0.11 * max(0.0, min(1.0, speed - 1)))


class KittenVoice(Voice):
	"""Kitten, and Kokoro and Kale exported to the same inputs."""

	max_model_speed = 1.25
	unpacks_below = float("inf")
	DIM = 256
	styles = None

	def target_speed(self, speed):
		return slow_above_normal(speed)

	def chunks(self, text):
		tie = ord("^") if self.config.replace else 0
		return phoneme_chunks(self.nv, self.config.espeak_voice, text, cap=400, tie=tie)

	def ids(self, ipa):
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
		# Kitten closes with its "$" (10), Kokoro, Kale and Paradee ("$" is 0) with the blank alone.
		return out + ([10, 0] if (c.ids.get("$") or [10])[0] else [0])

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
	unpacks_below = 0

	def chunks(self, text):
		if self.config.tones:
			text = tiny_tonal_text(text)
		return phoneme_chunks(self.nv, self.config.espeak_voice, text, cap=400)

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


def read_ids(sounds, c, end_mark="."):
	"""TinyTonal.readIds: hangulPinyin.c's sounds, each a symbol and a capital letter for tone * 4 + place, in Kazakh and Hebrew the stress, in ja_yomi pitch."""
	none = 3 if c.voice_reader in ("hangul", "pinyin") else 0
	tokens, extra = [c.ids["^"][0]], [none]
	after_sound = False
	for word in sounds.split():
		start = 0
		for i, ch in enumerate(word):
			if not "A" <= ch <= "Z":
				continue
			got = c.ids.get(word[start:i])
			if got:
				if start == 0 and after_sound:
					tokens.append(c.ids["<sp>"][0])
					extra.append(none)
				tokens.append(got[0])
				extra.append(ord(ch) - ord("A"))
				after_sound = True
			start = i + 1
		mark = c.ids.get(word[start:start + 1])
		if mark and after_sound:
			tokens.append(mark[0])
			extra.append(none)
			after_sound = False
	if after_sound or len(tokens) == 1:
		tokens.append((c.ids.get(end_mark) or c.ids["."])[0])
		extra.append(none)
	return tokens + [c.ids["$"][0]], extra + [none]


_JA_SMALL = set("ァィゥェォャュョヮ")
_JA_VOWELS = set("aiueo")
_JA_ONE = {
	"ア": ("a",), "イ": ("i",), "ウ": ("u",), "エ": ("e",), "オ": ("o",),
	"カ": ("k", "a"), "キ": ("k", "i"), "ク": ("k", "u"), "ケ": ("k", "e"), "コ": ("k", "o"),
	"ガ": ("g", "a"), "ギ": ("g", "i"), "グ": ("g", "u"), "ゲ": ("g", "e"), "ゴ": ("g", "o"),
	"サ": ("s", "a"), "シ": ("sh", "i"), "ス": ("s", "u"), "セ": ("s", "e"), "ソ": ("s", "o"),
	"ザ": ("z", "a"), "ジ": ("j", "i"), "ズ": ("z", "u"), "ゼ": ("z", "e"), "ゾ": ("z", "o"),
	"タ": ("t", "a"), "チ": ("ch", "i"), "ツ": ("ts", "u"), "テ": ("t", "e"), "ト": ("t", "o"),
	"ダ": ("d", "a"), "ヂ": ("j", "i"), "ヅ": ("z", "u"), "デ": ("d", "e"), "ド": ("d", "o"),
	"ナ": ("n", "a"), "ニ": ("n", "i"), "ヌ": ("n", "u"), "ネ": ("n", "e"), "ノ": ("n", "o"),
	"ハ": ("h", "a"), "ヒ": ("h", "i"), "フ": ("f", "u"), "ヘ": ("h", "e"), "ホ": ("h", "o"),
	"バ": ("b", "a"), "ビ": ("b", "i"), "ブ": ("b", "u"), "ベ": ("b", "e"), "ボ": ("b", "o"),
	"パ": ("p", "a"), "ピ": ("p", "i"), "プ": ("p", "u"), "ペ": ("p", "e"), "ポ": ("p", "o"),
	"マ": ("m", "a"), "ミ": ("m", "i"), "ム": ("m", "u"), "メ": ("m", "e"), "モ": ("m", "o"),
	"ヤ": ("y", "a"), "ユ": ("y", "u"), "ヨ": ("y", "o"),
	"ラ": ("r", "a"), "リ": ("r", "i"), "ル": ("r", "u"), "レ": ("r", "e"), "ロ": ("r", "o"),
	"ワ": ("w", "a"), "ヰ": ("i",), "ヱ": ("e",), "ヲ": ("o",), "ン": ("ɴ",), "ッ": ("cl",), "ヴ": ("v", "u"),
	"ヷ": ("v", "a"), "ヸ": ("v", "i"), "ヹ": ("v", "e"), "ヺ": ("v", "o"),
	"ァ": ("a",), "ィ": ("i",), "ゥ": ("u",), "ェ": ("e",), "ォ": ("o",),
	"ャ": ("y", "a"), "ュ": ("y", "u"), "ョ": ("y", "o"), "ヮ": ("w", "a"),
}
_JA_TWO = {
	h + v: (c, p)
	for h, c in (("キ", "ky"), ("ギ", "gy"), ("シ", "sh"), ("ジ", "j"), ("チ", "ch"), ("ニ", "ny"),
		("ヒ", "hy"), ("ビ", "by"), ("ピ", "py"), ("ミ", "my"), ("リ", "ry"), ("ヂ", "j"))
	for v, p in (("ャ", "a"), ("ュ", "u"), ("ョ", "o"), ("ェ", "e"))
}
_JA_TWO.update({
	"ファ": ("f", "a"), "フィ": ("f", "i"), "フェ": ("f", "e"), "フォ": ("f", "o"),
	"フュ": ("fy", "u"), "フャ": ("fy", "a"), "フョ": ("fy", "o"),
	"ティ": ("t", "i"), "ディ": ("d", "i"), "トゥ": ("t", "u"), "ドゥ": ("d", "u"),
	"テュ": ("ty", "u"), "デュ": ("dy", "u"), "テャ": ("ty", "a"), "テョ": ("ty", "o"),
	"デャ": ("dy", "a"), "デョ": ("dy", "o"),
	"ウィ": ("w", "i"), "ウェ": ("w", "e"), "ウォ": ("w", "o"),
	"ヴァ": ("v", "a"), "ヴィ": ("v", "i"), "ヴェ": ("v", "e"), "ヴォ": ("v", "o"),
	"ツァ": ("ts", "a"), "ツィ": ("ts", "i"), "ツェ": ("ts", "e"), "ツォ": ("ts", "o"),
	"スィ": ("s", "i"), "ズィ": ("z", "i"), "イェ": ("y", "e"),
	"クァ": ("kw", "a"), "クィ": ("kw", "i"), "クェ": ("kw", "e"), "クォ": ("kw", "o"), "クヮ": ("kw", "a"),
	"グァ": ("gw", "a"), "グィ": ("gw", "i"), "グェ": ("gw", "e"), "グォ": ("gw", "o"), "グヮ": ("gw", "a"),
})


# Letters alone and short words of capitals, which the reading model leaves out or misreads
_JA_LETTERS = re.compile("(?<![0-9A-Za-z'’])(?<![0-9] (?=[A-Z]{2}))(?<![A-Za-z]{2}[ -])([A-Z]{1,3}|[a-z])(?![A-Za-z]|['’][A-Za-z]|[ -][A-Za-z]{2})")
_JA_LETTER_NAMES = dict(zip("ABCDEFGHIJKLMNOPQRSTUVWXYZ", (
	"エー ビー シー ディー イー エフ ジー エイチ アイ ジェー ケー エル エム "
	"エヌ オー ピー キュー アール エス ティー ユー ブイ ダブリュー エックス ワイ ゼット").split(" ")))
# Greek letters as signs, and Latin ones with accents: it leaves those out too
_JA_SIGNS = re.compile("[α-ωΔΣΩ](?![Α-ώ])(?<![Α-ώ].)|[À-ɏ]")
_JA_NAMES = dict(pair.split("=") for pair in ("ON=オン OFF=オフ NO=ノー NEW=ニュー TOP=トップ UP=アップ GO=ゴー "
	"α=アルファ β=ベータ γ=ガンマ δ=デルタ θ=シータ λ=ラムダ μ=ミュー π=パイ σ=シグマ φ=ファイ ω=オメガ Δ=デルタ Σ=シグマ Ω=オメガ").split(" "))


def _ja_plain(text):
	"""The text as the reading model takes it: plain forms of letters and signs, lone letters by name."""
	text = _JA_SIGNS.sub(lambda m: _JA_NAMES.get(m[0]) or unicodedata.normalize("NFD", m[0])[0], unicodedata.normalize("NFKC", text))
	return _JA_LETTERS.sub(lambda m: _JA_NAMES.get(m[0]) or "".join(_JA_LETTER_NAMES[c] for c in m[0].upper()), text)


def _ja_argmax_rows(t, nv=None):
	shape, _typ, ptr, count = t.info()
	if not count or not ptr or len(shape) < 3:
		return []
	seq, cls = int(shape[1]), int(shape[2])
	fn = getattr(nv, "nv_argmax_rows", None) if nv is not None else None
	if fn is not None:
		out = (c_int * seq)()
		if fn(ptr, seq, cls, out) == 0:
			return list(out)
	arr = (c_float * (seq * cls)).from_address(ptr)
	out = []
	for i in range(seq):
		off = i * cls
		row = arr[off:off + cls]
		out.append(row.index(max(row)))
	return out


def _ja_split_moras(kana):
	out, i = [], 0
	while i < len(kana):
		pair = kana[i:i + 2]
		if len(pair) == 2 and pair[1] in _JA_SMALL and pair in _JA_TWO:
			out.append(pair)
			i += 2
		else:
			out.append(kana[i])
			i += 1
	return out


def _ja_moras_of(plain):
	out, i = [], 0
	while i < len(plain):
		pair = plain[i:i + 2]
		if len(pair) == 2 and pair[1] in _JA_SMALL and pair in _JA_TWO:
			out.append(_JA_TWO[pair])
			i += 2
			continue
		ch = plain[i]
		if ch == "ー":
			if out and out[-1] == ("ɴ",):
				out.append(("ɴ",))
			else:
				last = next((p for m in reversed(out) for p in reversed(m) if p in _JA_VOWELS), None)
				if last is not None:
					out.append((last,))
		elif ch in _JA_ONE:
			out.append(_JA_ONE[ch])
		i += 1
	return out


def _ja_encode_layer1(text, moras, falls, bounds, longs, boundaries):
	"""Encode chibi-yomi predictions in read_ids format (pitch 0..3 as A..D; moraic N -> lowercase ɴ)."""
	tok = []
	for j, m in enumerate(moras):
		tok.append(m)
		if j < len(falls) and falls[j]:
			tok.append("'")
		if j + 1 < len(moras) and j < len(bounds) and 0 < bounds[j] < len(boundaries):
			tok.append(boundaries[bounds[j]])
	phrases, cur = [], []
	for c in "".join(tok):
		if c in "/_":
			phrases.append(("".join(cur), c))
			cur = []
		elif c != "？":
			cur.append(c)
	phrases.append(("".join(cur), ""))
	all_moras, high, breaks, falls_end = [], [], [], []
	for phrase, sep in phrases:
		plain = phrase.replace("'", "")
		if not plain:
			continue
		these = _ja_moras_of(plain)
		n = len(these)
		if not n:
			continue
		at = phrase.find("'")
		nucleus = len(_ja_moras_of(phrase[:at])) if at > 0 else n
		if nucleus >= n:
			nucleus = 0
		for j in range(n):
			high.append(j == 0 if nucleus == 1 else j > 0 and (nucleus == 0 or j < nucleus))
			breaks.append("")
			falls_end.append(False)
		all_moras.extend(these)
		if phrase.endswith("'"):
			falls_end[-1] = True
		if sep:
			breaks[-1] = sep
	if not all_moras:
		return ""
	breaks[-1] = ""
	spoken = []
	for j, m in enumerate(all_moras):
		if spoken and j < len(longs) and longs[j] and len(m) == 1:
			before = next((p for pm in reversed(spoken) for p in reversed(pm) if p in _JA_VOWELS), None)
			if (before, m[0]) in (("o", "u"), ("e", "i")):
				m = (before,)
		spoken.append(m)
	out = []
	for j, m in enumerate(spoken):
		last_of = bool(breaks[j]) or j + 1 == len(spoken)
		val = 1 if not high[j] else (3 if not last_of and not high[j + 1] else 2)
		if falls_end[j]:
			val = 3
		code = chr(ord("A") + val)
		for ph in m:
			out.append(ph + code)
		if breaks[j] == "/":
			out.append(" ")
		elif breaks[j] == "_":
			out.append(", ")
	trailing = ""
	for c in reversed(text.strip()):
		if c.isalnum() or c == "_":
			break
		trailing = c + trailing
	fin = "?" if "?" in trailing else "!" if "!" in trailing else "." if trailing.strip() else ""
	if fin:
		out.append(fin)
	return "".join(out)


class JaYomi:
	"""On-demand Japanese reading and pitch-accent frontend (simulacra-inc/chibi-yomi, Apache-2.0)."""
	FILES = ("reading.onnx", "accent.onnx", "yomi.json")

	def __init__(self, nv, reading_path, accent_path, meta_path, threads=2):
		self.nv = nv
		self._lock = threading.Lock()
		self._closed = False
		with open(meta_path, encoding="utf-8") as f:
			meta = json.load(f)
		self.max_chars = int(meta.get("max_chars", 512))
		self.chars = {}
		unk_char = 0
		for i, s in enumerate(meta["chars"]):
			if len(s) == 1:
				self.chars[s] = i
			elif s == "<unk>":
				unk_char = i
		self.unk_char = unk_char
		self.moras = {s: i for i, s in enumerate(meta["moras"])}
		self.unk_mora = self.moras.get("<unk>", 0)
		self.tokens = meta["tokens"]
		self.boundaries = meta["boundaries"]
		t = max(1, min(4, threads))
		self.reading = Session(nv, reading_path, t, optimized_copy(reading_path), False)
		try:
			self.accent = Session(nv, accent_path, t, optimized_copy(accent_path), False)
		except BaseException:
			self.reading.close()
			raise

	def close(self):
		with self._lock:
			self._closed = True
			for name in ("accent", "reading"):
				sess = getattr(self, name, None)
				if sess is not None:
					sess.close()
					setattr(self, name, None)

	def _split_long(self, text):
		parts, pos, n = [], 0, len(text)
		while pos < n:
			if n - pos <= self.max_chars:
				tail = text[pos:].strip()
				if tail:
					parts.append(tail)
				break
			cut = -1
			for i in range(pos + self.max_chars - 1, pos + self.max_chars // 2, -1):
				if text[i] in "、，,；;" or text[i].isspace():
					cut = i + 1
					break
			if cut < 0:
				cut = pos + self.max_chars
			piece = text[pos:cut].strip()
			if piece:
				parts.append(piece)
			pos = cut
		return parts

	def _read_sentence(self, norm):
		norm = norm[:self.max_chars]
		if not norm:
			return ""
		c_ids = [self.chars.get(ch, self.unk_char) for ch in norm]
		with self._lock:
			if self._closed or self.reading is None or self.accent is None:
				return ""
			r_out = self.reading.run({"chars": Tensor.make(self.nv, INT64, c_ids, [1, len(c_ids)])})
			mem_t = r_out[self.reading.outputs[0]]
			kana_t = r_out[self.reading.outputs[1]]
			prev, kana = -1, []
			for idx in _ja_argmax_rows(kana_t, self.nv):
				if idx != prev and idx != 0 and idx < len(self.tokens):
					kana.append(self.tokens[idx])
				prev = idx
			mora_list = _ja_split_moras("".join(kana))
			if not mora_list:
				return ""
			m_ids = [self.moras.get(m, self.unk_mora) for m in mora_list]
			a_out = self.accent.run({
				"moras": Tensor.make(self.nv, INT64, m_ids, [1, len(m_ids)]),
				"memory": mem_t,
			})
			falls = _ja_argmax_rows(a_out[self.accent.outputs[0]], self.nv)
			bounds = _ja_argmax_rows(a_out[self.accent.outputs[1]], self.nv)
			longs = [x != 0 for x in _ja_argmax_rows(a_out[self.accent.outputs[2]], self.nv)]
		return _ja_encode_layer1(norm, mora_list, falls, bounds, longs, self.boundaries)

	def chunks(self, text):
		if not text:
			return []
		out, start, n = [], 0, len(text)
		while start < n:
			end, ends = start, False
			while end < n:
				ch = text[end]
				end += 1
				if ch in "。？！?!\n":
					ends = True
					break
			piece = _ja_plain(text[start:end]).strip()
			if piece:
				subs = [piece] if len(piece) <= self.max_chars else self._split_long(piece)
				for i, sub in enumerate(subs):
					encoded = self._read_sentence(sub)
					if encoded:
						out.append((encoded, ends and i + 1 == len(subs)))
			start = end
		return out


_HE_CONSONANTS = " b v d h z χ t j k l m n s f p ts tʃ w ʔ ɡ ʁ ʃ ʒ dʒ".split(" ")
_HE_VOWELS = " a e i o u".split(" ")
# What each letter can be: indexes of _HE_CONSONANTS, 0 silent
_HE_ALLOWED = {letter: tuple(map(int, ids.split("/"))) for letter, ids in (pair.split("=") for pair in (
	"א=19/0 ב=1/2 ג=20/24 ד=3 ה=4/0 ו=2/18/0 ז=5/23 ח=6 ט=7 י=8/0 כ=9/6 ך=9/6 ל=10 מ=11 ם=11 נ=12 ן=12 ס=13 "
	"ע=19/0 פ=15/14 ף=15/14 צ=16/17 ץ=16/17 ק=9 ר=21 ש=22/13 ת=7").split())}
_HE_GERESH = {"ץ": "tʃ", "צ": "tʃ", "ז": "ʒ", "ג": "dʒ"}
_HE_LETTERS = dict(pair.split("=") for pair in (
	"א=אלף;ב=בית;ג=גימל;ד=דלת;ה=הא;ו=וו;ז=זין;ח=חית;ט=טית;י=יוד;כ=כף;ך=כף סופית;ל=למד;מ=מם;ם=מם סופית;נ=נון;ן=נון סופית;"
	"ס=סמך;ע=עין;פ=פא;ף=פא סופית;צ=צדי;ץ=צדי סופית;ק=קוף;ר=ריש;ש=שין;ת=תו").split(";"))
# Other words in Hebrew text: eSpeak's sounds in those of the voice, longest first
_HE_LATIN = sorted((pair.split("=") for pair in (
	"tʃ=tʃ dʒ=dʒ eɪ=e,j aɪ=a,j ɔɪ=o,j aʊ=a,u oʊ=o əʊ=o ɜː=e,ʁ ɚ=e,ʁ ɝ=e,ʁ θ=t ð=d ŋ=n,ɡ ɹ=ʁ r=ʁ ɾ=d ɫ=l g=ɡ x=χ "
	"æ=e ʌ=a ɐ=a ɑ=a ɒ=o ɔ=o ə=e ɛ=e ɪ=i ᵻ=i ʊ=u").split()), key=lambda p: -len(p[0]))
_HE_QUOTES = str.maketrans({**dict.fromkeys("׳’‘‚‛`´", "'"), **dict.fromkeys("״“”„‟«»", '"'), "–": "—", "―": "—"})
_HE_CLAUSE = re.compile(r"[^\n]*?(?:[,;:.?!…—]+[\"')\]]*(?=\s|$)|\n|$)", re.S)
_HE_ENDS = re.compile(r"[.?!…][,;:.?!…—]*[\"')\]\s]*$")
_HE_OTHER_WORD = re.compile(r"[^\W\d_א-ת]+(?:'[a-z]+)?")
_HE_NUMBER = r"\d+(?:,\d{3})*(?:\.\d+)*"
_HE_MONEY = {"₪": " שקל ", "$": " דולר ", "€": " אירו "}


def _he_numbers(text):
	"""Numbers, times, percentages and money in words."""
	if not any(ch.isdigit() or ch in _HE_MONEY for ch in text):
		return text
	text = re.sub("(?<=[א-ת])[-־]?(?=\\d)", "", text)  # a prefix letter stays with the number's first word
	text = re.sub(r"(?<!\S)[-−](?=\d)", "מינוס ", text)
	text = re.sub(r"\b(\d{1,2}):(\d{2})\b", lambda m: m[1] if m[2] == "00" else f"{m[1]} ו {m[2]}", text)
	text = re.sub(rf"([₪$€])\s?({_HE_NUMBER})", lambda m: m[2] + _HE_MONEY[m[1]], text)
	text = re.sub(r"(\d)\s?%", r"\1 אחוז", text)
	for sign, word in _HE_MONEY.items():
		text = text.replace(sign, word)
	words = naturalText.number_words("he")
	if words is None:
		return text
	# Number by number: the spaces around them stay, and a prefix letter joins on
	return re.sub(_HE_NUMBER, lambda m: words(m[0]).strip(), text)


class HebrewReader:
	"""Hebrew letters to sounds with vowels and stress (renikud, CC BY 4.0). HebrewReader.java."""
	FILES = ("renikud.onnx",)
	MOST = 400  # letters a run
	PIECE = 200  # letters of a clause read and placed as one: without a mark for longer, it is cut at a space

	def __init__(self, nv, model, threads=2):
		self.nv = nv
		self._lock = threading.Lock()
		self.session = Session(nv, model, max(1, min(4, threads)), optimized_copy(model), False)

	def close(self):
		with self._lock:
			if self.session is not None:
				self.session.close()
				self.session = None

	@staticmethod
	def letter_id(ch):
		if "א" <= ch <= "ת":
			return ord(ch) - ord("א") + 74
		if "a" <= ch <= "z":
			return ord(ch) - ord("a") + 5
		if "0" <= ch <= "9":
			return ord(ch) - ord("0") + 31
		if ch.isspace():
			return 73
		at = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~".find(ch)
		return 41 + at if at >= 0 else 101 if ch == "־" else 3

	def _letters(self, text):
		"""For each character its consonant's scores, its vowel and how likely the stress is there."""
		ids = [1] + [self.letter_id(ch) for ch in text] + [2]
		n = len(ids)
		with self._lock:
			if self.session is None:
				return None
			out = self.session.run({
				"input_ids": Tensor.make(self.nv, INT64, ids, [1, n]),
				"attention_mask": Tensor.make(self.nv, INT64, [1] * n, [1, n]),
			})
			return tuple(out[k].floats() for k in ("consonant_logits", "vowel_logits", "stress_logits"))

	def _other(self, word):
		"""An English word, or one in a third alphabet, which eSpeak reads in its language, in the voice's sounds."""
		raw = _phonemize(self.nv, "en-us", word, 0)
		ipa = "".join(f[3] for f in (r.split(FIELD_SEP) for r in raw.split(RECORD_SEP)) if len(f) >= 4)
		out, stress, i = [], False, 0
		while i < len(ipa):
			if ipa[i] == "ˈ":
				stress = True
			pair = next((p for p in _HE_LATIN if ipa.startswith(p[0], i)), None)
			for sound in pair[1].split(",") if pair else [ipa[i]]:
				if sound in _HE_VOWELS:
					out.append(sound + ("B" if stress else "A"))
					stress = False
				elif sound in _HE_CONSONANTS:
					out.append(sound + "A")
			i += len(pair[0]) if pair else 1
		return "".join(out)

	def _encode(self, text, start, end, scores):
		"""The words of text[start:end] as read_ids takes them."""
		consonants, vowels, stresses = scores
		said = []
		for m in re.compile(r"\S+").finditer(text, start, end):
			at = range(m.start(), m.end())
			stressed = max(at, key=lambda i: stresses[2 * (i + 1) + 1])
			out, pending, skip = [], False, m.start()
			for i in at:
				ch = text[i]
				if i < skip:
					continue
				allowed = _HE_ALLOWED.get(ch)
				if allowed is None:
					run = _HE_OTHER_WORD.match(text, i, m.end())
					if run:
						skip = run.end()
						out.append(self._other(run[0]))
					continue
				row = 25 * (i + 1)
				after = text[i + 1:i + 2]
				consonant = _HE_GERESH.get(ch) if after == "'" else None
				if consonant is None:
					consonant = _HE_CONSONANTS[max(allowed, key=lambda c: consonants[row + c])]
				row = 6 * (i + 1)
				scored = vowels[row:row + 6]
				vowel = _HE_VOWELS[scored.index(max(scored))]
				pending = pending or i == stressed
				sound = ""
				if vowel:
					sound = vowel + ("B" if pending else "A")
					pending = False
				if consonant:
					# "ruach": the a of a last chet comes before it
					last = ch == "ח" and vowel == "a" and not after.isalpha()
					sound = sound + consonant + "A" if last else consonant + "A" + sound
				out.append(sound)
			mark = next((c for c in reversed(m[0]) if c in ",.?!;:—…"), "") if not m[0][-1].isalnum() else ""
			said.append("".join(out) + mark)
		return " ".join(w for w in said if w) + " "

	def _pieces(self, text):
		for m in _HE_CLAUSE.finditer(text):
			at, end = m.span()
			while end - at > self.PIECE:
				cut = text.rfind(" ", at + 1, at + self.PIECE + 1) + 1 or at + self.PIECE
				yield at, cut, text[at:cut]
				at = cut
			if at < end:
				yield at, end, text[at:end]

	def clauses(self, text):
		"""[(start, end, sounds, ends a sentence)]; start and end count in text."""
		letter = _HE_LETTERS.get(text.strip())
		if letter:
			return [(0, len(text), sounds, ends) for _s, _e, sounds, ends in self.clauses(letter)]
		out, parts, sentence = [], [], ""

		def read():
			nonlocal parts, sentence
			read_as = sentence.rstrip()
			if read_as[-1:].isalnum():
				read_as += "."  # a lone word is read better so
			scores = self._letters(read_as) if read_as else None
			if scores:
				for start, end, a, b, ends in parts:
					sounds = self._encode(sentence, a, b, scores)
					if sounds.strip():
						out.append((start, end, sounds, ends))
			parts, sentence = [], ""

		for start, end, raw in self._pieces(text.translate(_HE_QUOTES)):
			said = "".join(c for c in unicodedata.normalize("NFKD", raw) if unicodedata.category(c) != "Mn")
			said = _he_numbers(said.lower()).strip()
			if not said:
				continue
			ends = raw[-1] == "\n" or _HE_ENDS.search(raw) is not None
			while len(said) > self.MOST:
				cut = said.rfind(" ", 1, self.MOST)
				cut = cut if cut > 0 else self.MOST
				read()
				sentence = said[:cut]
				parts.append((start, end, 0, cut, False))
				said = said[cut:].strip()
			if len(sentence) + len(said) > self.MOST:
				read()
			a = len(sentence)
			sentence += said + " "
			parts.append((start, end, a, a + len(said), ends))
			if ends:
				read()
		read()
		return out

	def chunks(self, text):
		return group_clauses([(sounds, ends) for _s, _e, sounds, ends in self.clauses(text)], 120, 440, 800) if text else []


class WordStress:
	"""Where a word is stressed, for a language whose stress eSpeak's rules do not know (Belarusian: right for half
	of the words, with this for 19 in 20): a list of words, else a small model. WordStress.java."""
	FILE = "be_stress.onnx"
	LONGEST = 48  # letters the model takes, the last ones of a longer word
	KEEP = 2000
	MARK = "\u0301"
	SOUNDS = frozenset("aeiouyɐəɛɔɪɨʊ")

	def __init__(self, nv, model, config, threads=2):
		self.nv = nv
		self._letters = {ch: i + 2 for i, ch in enumerate(config["letters"])}
		self._vowels = frozenset(config["vowels"])
		self._stressed = frozenset(config["stressed"])  # letters that stand only where the stress is
		letters = "".join(sorted(self._letters.keys() | self._vowels))
		self._word = re.compile(f"([{letters}{self.MARK}]+)|[0-9]+|[^\\W\\d_]+|[%№+=&@#$€]")
		self._places = {}
		self._listed = {w.replace(self.MARK, ""): self._marked(w) for w in config.get("words", "").split()}
		self._lock = threading.Lock()
		self.session = Session(nv, model, max(1, min(4, threads)), optimized_copy(model), False)

	def close(self):
		with self._lock:
			if self.session is not None:
				self.session.close()
				self.session = None

	def _marked(self, word):
		"""Which vowel of the word has the mark, from 0; None if it stands before them all."""
		return sum(ch in self._vowels for ch in word[:word.index(self.MARK)]) - 1 if word[0] != self.MARK else None

	def _place(self, word):
		"""Which vowel of the word is stressed, from 0; None if that cannot be said."""
		if self.MARK in word:
			return self._marked(word)
		place = self._listed.get(word)
		if place is not None:
			return place
		vowels = [i for i, ch in enumerate(word) if ch in self._vowels]
		sure = [n for n, i in enumerate(vowels) if word[i] in self._stressed]
		if len(sure) == 1:
			return sure[0]
		with self._lock:
			if word in self._places:
				return self._places[word]
			if self.session is None:
				return None
			end = word[-self.LONGEST:]
			ids = [self._letters.get(ch, 1) for ch in end]
			out = self.session.run({"ids": Tensor.make(self.nv, INT64, ids, [1, len(ids)])})["logits"].floats()
			cut = len(word) - len(end)
			place = max((n for n, i in enumerate(vowels) if i >= cut), key=lambda n: out[vowels[n] - cut], default=None)
			if len(self._places) >= self.KEEP:
				self._places.clear()
			self._places[word] = place
			return place

	def _match(self, counts, words):
		"""For each spoken word, by its number of vowels, which word of the text it is, or None. None among the words
		stands for a number or a foreign word, which may be any number of spoken ones."""
		n, m = len(counts), len(words)
		have = [sum(ch in self._vowels for ch in w) if w else 0 for w in words]
		cost = [[0] * (m + 1) for _ in range(n + 1)]  # words left over from (i, j) to the ends
		for i in range(n, -1, -1):
			for j in range(m, -1, -1):
				if i == n and j == m:
					continue
				free = j < m and words[j] is None
				ways = []
				if i < n and j < m and counts[i] == have[j]:
					ways.append(cost[i + 1][j + 1])
				if i < n:
					ways.append(cost[i + 1][j] + (0 if free else 1))
				if j < m:
					ways.append(cost[i][j + 1] + (0 if free else 1))
				cost[i][j] = min(ways)
		out, i, j = [None] * n, 0, 0
		while i < n and j < m:
			free = words[j] is None
			if counts[i] == have[j] and cost[i][j] == cost[i + 1][j + 1]:
				out[i] = words[j]
				i, j = i + 1, j + 1
			elif cost[i][j] == cost[i + 1][j] + (0 if free else 1):
				i += 1
			else:
				j += 1
		return out

	def apply(self, ipa, text):
		"""eSpeak's sounds of the text with each word's stress where it belongs."""
		text = re.sub("['’‘]", "ʼ", unicodedata.normalize("NFC", text.lower()))
		words = [m[1] for m in self._word.finditer(text)
			if m[1] is None or any(ch in self._vowels for ch in m[1])]
		said = ipa.split(" ")
		vowels = [[i for i, ch in enumerate(sounds) if ch in self.SOUNDS] for sounds in said]
		spoken = [k for k, v in enumerate(vowels) if v]
		for k, word in zip(spoken, self._match([len(vowels[k]) for k in spoken], words)):
			place = self._place(word) if word and len(vowels[k]) > 1 else None
			if place is not None:
				i, sounds = vowels[k][place], said[k]
				said[k] = re.sub("[ˈˌ]", "", sounds[:i]) + "ˈ" + re.sub("[ˈˌ]", "", sounds[i:])
		return " ".join(said)


class TinyVocaVoice(Voice):
	# A sentence 62 -> 48 ms for 15 MB of memory. Indic (218 -> 159) and Vanya (221 -> 175)
	# take 80-95 MB for it: a setting (Engine.unpack_large).
	SMALL = 12_000_000
	unpacks_below = SMALL
	uses_style = True
	max_model_speed = 1.25
	takes_end_mark = True
	reader = None  # an eSpeak voice, or the path of a dictionary (nv_phonemize)
	_reading = None  # JaYomi, HebrewReader or WordStress: a model that reads the text
	_PACE_AT = (1.0, 1.1, 1.2, 1.3, 1.6, 1.8)
	_PACE = (0.876, 0.833, 0.808, 0.801, 0.796, 0.772)

	def load(self, threads):
		config = self.config
		self.keys = sorted((k for k in config.ids if not k.startswith("<") and k not in "_^$"), key=len, reverse=True)
		self._keys_by_first = self._bucket_keys(self.keys)
		self._replace_by_first = self._bucket_replace(getattr(config, "replace", ()))
		self._end_ids = {config.ids[m][0] for m in ",.?!;:" if config.ids.get(m)}
		self.reader = config.voice_reader or (
			self.files(config.dictionary) if config.dictionary else config.espeak_voice)
		if config.voice_reader == "ja_yomi":
			self._reading = JaYomi(self.nv, self.files("reading.onnx"), self.files("accent.onnx"),
				self.files("yomi.json"), threads)
		elif config.voice_reader == "renikud":
			self._reading = HebrewReader(self.nv, self.files("renikud.onnx"), threads)
		elif config.word_stress:
			self._reading = WordStress(self.nv, self.files(WordStress.FILE), config.word_stress, threads)
		try:
			super().load(threads)
		except BaseException:
			if self._reading is not None:
				self._reading.close()
				self._reading = None
			raise

	@staticmethod
	def _bucket_keys(keys):
		buckets = {}
		for k in keys:
			if k:
				buckets.setdefault(k[0], []).append(k)
		return buckets

	@staticmethod
	def _bucket_replace(replace):
		buckets = {}
		for a, b in replace:
			if a:
				buckets.setdefault(a[0], []).append((a, b))
		return buckets

	def close(self):
		if self._reading is not None:
			self._reading.close()
			self._reading = None
		super().close()

	def _warmup_token(self):
		tok = super()._warmup_token()
		return tok + "B" if tok and self.config.voice_reader else tok  # a vowel, as read_ids takes it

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
		if self.config.voice_reader in ("ja_yomi", "renikud"):
			return self._reading.chunks(text) if self._reading is not None else []
		if self.config.tones:
			text = tiny_tonal_text(text)
		# A sound of the readers of our own takes twice the room of one of IPA
		room = 2 if self.config.voice_reader else 1
		stress = self._reading.apply if self._reading is not None and self.config.word_stress else None
		return phoneme_chunks(self.nv, self.reader, text, first=60 * room, later=220 * room, cap=400 * room, sounds_transform=stress)

	def ids(self, ipa, end_mark="."):
		c = self.config
		if c.voice_reader:
			return read_ids(ipa, c, end_mark)
		if c.tones:
			return tiny_tonal_ids(ipa, c, self.keys, end_mark)
		s = ipa.strip()
		if c.replace:
			r_buckets = getattr(self, "_replace_by_first", None)
			if r_buckets is None:
				r_buckets = self._bucket_replace(c.replace)
				self._replace_by_first = r_buckets
			out, i = [], 0
			while i < len(s):
				bucket = r_buckets.get(s[i])
				if bucket:
					for a, b in bucket:
						if s.startswith(a, i):
							out.append(b)
							i += len(a)
							break
					else:
						out.append(s[i])
						i += 1
				else:
					out.append(s[i])
					i += 1
			s = "".join(out)
		k_buckets = getattr(self, "_keys_by_first", None)
		if k_buckets is None:
			k_buckets = self._bucket_keys(self.keys)
			self._keys_by_first = k_buckets
		end_ids = getattr(self, "_end_ids", None)
		if end_ids is None:
			end_ids = {c.ids[m][0] for m in ",.?!;:" if c.ids.get(m)}
			self._end_ids = end_ids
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
			bucket = k_buckets.get(ch)
			match = next((k for k in bucket if s.startswith(k, i)), None) if bucket else None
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
		if len(tokens) > 1 and tokens[-1] == gap:
			tokens.pop()
			stress.pop()
		if tokens[-1] not in end_ids:
			close = c.ids.get(end_mark) or c.ids["."]
			tokens.append(close[0])
			stress.append(0)
		return tokens + [c.ids["$"][0]], stress + [0]

	def pitch_range(self):
		"""How far the melody moves, from the speaking style (PiperModel.Manner.pitchRange)."""
		noise = self.noise[0]
		return 1.0 if self.config.tones or noise == 1 else 0.6 if noise < 1 else 1.4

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
			# As ModelInputs.TINY_VOCA; a tone language's words are told apart by pitch.
			"pitch_range": Tensor.make(self.nv, FLOAT, [self.pitch_range()], one),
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


def ascii_digits(text):
	"""Digits of other scripts as 0-9, one for one: Pocket knows no others and passed over them."""
	return text if text.isascii() else re.sub(r"[^\W0-9]", lambda m: str(int(m[0])) if m[0].isdecimal() else m[0], text)


class PocketVoice(Voice):
	"""Kyutai Pocket TTS 18M: a flow LM stepped frame by frame, Mimi decoding as it goes."""

	# Pocket takes no model speed input (Android: modelSpeed 1f, libsonic
	# does the rest): clamping to 1.0 leaves sonic to handle all rate scaling
	# including slow speeds below 1.0.
	min_model_speed = 1.0
	max_model_speed = 1.0
	pocket = True
	takes_end_mark = True
	decoder = None
	FIRST_FRAMES = 2

	def load(self, threads):
		with open(self.files("pocket.json"), encoding="utf-8") as f:
			self.meta = m = json.load(f)
		self.tokenizer = _SentencePiece(self.files("tokenizer.json"))
		super().load(threads)
		self.decoder = self.open(self.files("decoder.onnx"), threads)
		with open(self.files("voice.bin"), "rb") as f:
			raw = f.read()
		per_position = 2 * m["layers"] * m["kv_heads"] * m["head_dim"]
		self.positions = len(raw) // 2 // per_position
		cache = (c_float * (len(raw) // 2))(*struct.unpack(f"<{len(raw) // 2}e", raw))
		self.past0 = Tensor.make(self.nv, FLOAT, cache,
			[m["layers"], 2, 1, self.positions, m["kv_heads"], m["head_dim"]])
		self.replace = {k: v for k, v in (m.get("replace_characters") or {}).items() if len(k) == 1}

	def warm_up(self):
		self.render_stream("Hi.", lambda *a: None, lambda: False)

	def close(self):
		super().close()
		if self.decoder is not None:
			self.decoder.close()
			self.decoder = None

	def chunks(self, text, model_speed=1.0):
		return sentence_chunks(ascii_digits(text), model_speed)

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


def plenty_of_memory():
	"""Whether this computer has 8 GB or more (Windows reports a little less)."""
	kilobytes = ctypes.c_ulonglong()
	return bool(ctypes.windll.kernel32.GetPhysicallyInstalledSystemMemory(byref(kilobytes))) and kilobytes.value >= 7_500_000


def optimized_copy(model):
	"""<model>.<runtime>.ort beside a model: its graph optimized for this machine."""
	return f"{model}.{ORT_TAG}.ort"


ORT_TAG = "1.32.0"


class _Span:
	"""The speech in a model's output, after its lead-in. Holds the output, which owns the memory."""

	def __init__(self, tensor, rate):
		self.tensor = tensor
		_shape, _type, ptr, count = tensor.info()
		# A bogus durations tensor must never trim real speech away: the
		# lead-in is at most half a second, and never most of the chunk.
		lead = min(getattr(tensor, "lead_samples", 0) or 0, count, rate // 2)
		self.lead = lead if lead < count else 0
		self.ptr, self.count = ptr + 4 * self.lead, count - self.lead


class _Reading:
	"""A text cut into a voice's chunks at one speed, and the model's audio of each."""

	def __init__(self, engine, voice, text, speed):
		self.engine, self.voice = engine, voice
		if voice.config.normal_speed_short_input and speed > 1.0 and len(text.split()) <= 4:
			speed = 1.0
		self.speed = voice.target_speed(speed)
		self.model_speed = voice.clamp_model_speed(self.speed)

	def chunks(self, text, continuation):
		"""[(chunk, the mark its reading closes with, whether it ends a sentence)]

		A clause piece that does not end the sentence keeps its comma, or every
		clause join would sound like a full stop; so does the last one of a text
		more words follow. Only voices that add the closing mark themselves are
		told: the others' chunks already carry their punctuation."""
		voice = self.voice
		chunks = voice.chunks(text, self.speed) if voice.pocket else voice.chunks(text)
		if not voice.takes_end_mark:
			return [(chunk, ".", ends) for chunk, ends in chunks]
		open_end = continuation and not text.rstrip().endswith((".", "!", "?", "…", ";", ":"))
		last = len(chunks) - 1
		return [(chunk, "." if (not open_end if i == last else ends) else ",", ends)
			for i, (chunk, ends) in enumerate(chunks)]

	def key(self, chunk, mark):
		"""Everything that shapes the model's output (PhraseCache)."""
		voice = self.voice
		return (voice.config.key, voice.stamp(), voice.config.speaker, round(self.model_speed, 3),
			voice.noise if voice.uses_style else (1.0, 1.0), chunk if mark == "." else chunk + "\0" + mark)

	def render(self, chunk, mark):
		key = self.key(chunk, mark)
		audio = self.engine.cache.get(key)
		if audio is None:
			voice, start = self.voice, time.perf_counter()
			audio = voice.render(chunk, self.model_speed, **({} if mark == "." else {"end_mark": mark}))
			pace = (time.perf_counter() - start) / max(1, len(chunk))
			voice.pace = max(pace, 0.7 * (voice.pace or 0.0) + 0.3 * pace)
			if audio is not None:
				self.engine.cache.put(key, audio, voice.config.sample_rate)
		return audio


class _Ahead:
	"""A chunk rendered before its turn, on the engine's render thread.

	Not at once, but in time for the end of what plays before it: moving line by line,
	nearly all of it would be work for nothing."""

	SPARE = 0.6  # seconds: NVDA's player takes audio up to 0.4 s before it is heard

	def __init__(self, reading, chunk, mark, stopped):
		self.key, self.voice = reading.key(chunk, mark), reading.voice
		self._stopped, self._wanted, self._dropped = stopped, threading.Event(), False
		pace = self.voice.pace
		due = reading.engine.plays_until - self.SPARE - 1.5 * pace * len(chunk) if pace else 0.0

		def work():
			while not self._over():
				left = due - time.monotonic()
				if left <= 0 or self._wanted.wait(min(left, 0.05)):
					break
			return None if self._over() else reading.render(chunk, mark)

		self._future = reading.engine._executor().submit(work)

	def _over(self):
		return self._dropped or self._stopped()

	def result(self):
		"""The audio, waiting for it; None when it was given up."""
		self._wanted.set()
		return self._future.result()

	def drop(self):
		"""Nobody will hear it; a render already running goes on to its end."""
		self._dropped = True
		self._wanted.set()

	def busy(self):
		return not self._future.done()

	def when_done(self, function):
		self._future.add_done_callback(lambda _future: function())


class _Utterance(_Reading):
	"""One text spoken with one voice: model audio -> level, trims and pauses -> libsonic -> player."""

	SENTENCE_END = tuple(".!?…।॥꯫۔؟。！？")

	def __init__(self, engine, voice, text, out_rate, speed, pitch, volume, feed, stopped, pause_scale, tone=None, upcoming=None):
		super().__init__(engine, voice, text, speed)
		self.nv = engine.nv
		self.rate = voice.config.sample_rate
		self.volume, self.feed, self.stopped = volume, feed, stopped
		self.upcoming = upcoming
		self.pause = max(0.25, min(4.0, (pause_scale or 100) / 100.0)) / max(1.0, self.speed)
		self.out_rate = out_rate
		self.pending = None  # the next chunk (_Ahead)
		self.then = None  # what to do once the chunk being said has begun to play
		self.gain = 1.0  # what brings the chunk to the level every voice has
		self.tone = (c_float * 6)(*tone) if tone else None  # the voice's fuller sound (nv_voice_tone)
		self.tone_state = (c_double * 13)()
		self.buf = (c_short * 8192)()
		self.sonic = self.nv.nv_sonic_open(self.rate, self.speed / self.model_speed, pitch, self.rate / out_rate, volume)
		if not self.sonic:
			raise NaturalError("libsonic stream open failed")

	def close(self):
		if self.pending is not None:
			self.pending.drop()
			if self.stopped() and self.pending.busy():
				# Terminate a render already running (with the native
				# pending-terminate flag it cannot be missed).
				self.engine.stop()
			with contextlib.suppress(Exception):
				self.pending.result()
		self.nv.nv_sonic_close(self.sonic)

	def run(self, text, continuation):
		voice = self.voice
		if voice.pocket and voice.level is None:
			self.engine._learn_pocket_level(voice, self.stopped)
		chunks = self.chunks(text, continuation)
		say = self._say_stream if voice.pocket else self._say_pieces if voice.split else self._say_whole
		for i, (chunk, mark, ends) in enumerate(chunks):
			if self.stopped():
				raise Stopped()
			following = chunks[i + 1] if i + 1 < len(chunks) else None
			say(chunk, mark, following)
			if following and not self.stopped():
				self._feed(self._silence((0.30 if ends else 0.08) * self.pause))
		# Here, not before the next text: NVDA drops the silence an utterance starts with.
		if (self.upcoming is not None and text.rstrip(" \t\r\n\"'”’»)]").endswith(self.SENTENCE_END)
				and not self.stopped() and self.upcoming() is not None):
			self._feed(self._silence(0.30 * self.pause))

	def _silence(self, seconds):
		return bytes(2 * int(self.out_rate * seconds))

	def _feed(self, pcm):
		engine = self.engine
		engine.plays_until = max(engine.plays_until, time.monotonic()) + len(pcm) / 2 / self.out_rate
		self.feed(pcm)

	def _prepare_upcoming(self):
		"""Render the start of the text after this one, so that it follows without a gap."""
		self.engine.prepare(self.upcoming, self.stopped)

	# One way to say a chunk per way a voice renders

	def _say_stream(self, chunk, mark, _following):
		"""Pocket: pieces as they decode, at the level learnt for the voice."""
		target = self.engine.TARGET_RMS
		self.gain = max(0.3, min(30.0, target / (self.voice.level or target)))
		self.nv.nv_sonic_volume(self.sonic, self.volume * self.gain)
		self.tone_state = (c_double * 13)()

		def emit(tensor, _first):
			self._push(_Span(tensor, self.rate), trim_start=False, trim_end=False)

		self.voice.render_stream(chunk, emit, self.stopped, end_mark=mark)
		self._push(None, flush=True)

	def _say_pieces(self, chunk, mark, following):
		"""A split Piper model: a long chunk starts speaking before all of it is decoded."""
		key = self.key(chunk, mark)
		audio = self.engine.prepared(key) or self.engine.cache.get(key)
		if audio is not None:
			self.then = None if following else self._prepare_upcoming
			self._say_audio(audio)
			return

		def emit(piece, first, last):
			if last and not following:
				self.then = self._prepare_upcoming
			# A phrase in one piece is levelled as its replay from the cache is.
			self._say_audio(piece, first, last)

		whole = self.voice.render_pieces(chunk, self.model_speed, self.speed / self.model_speed, emit, self.stopped)
		if whole is not None:
			self.engine.cache.put(key, whole, self.rate)

	def _say_whole(self, chunk, mark, following):
		"""Every other voice: the whole chunk, with the next one rendering meanwhile."""
		if self.pending is not None:
			audio, self.pending = self.pending.result(), None
		else:
			audio = self.engine.prepared(self.key(chunk, mark))
		if audio is None:
			audio = self.render(chunk, mark)
		self.then = (lambda: self._prefetch(*following[:2])) if following else self._prepare_upcoming
		if audio is not None:
			self._say_audio(audio)

	def _prefetch(self, chunk, mark):
		if not self.stopped() and not self.engine.cache.has(self.key(chunk, mark)):
			with contextlib.suppress(RuntimeError):  # switched off this moment: rendered when its turn comes
				self.pending = _Ahead(self, chunk, mark, self.stopped)

	# Audio

	def _say_audio(self, tensor, first=True, last=True):
		"""A chunk's audio, or one piece of it, cleaned, levelled and played."""
		span = _Span(tensor, self.rate)
		if first:
			self.tone_state = (c_double * 13)()
		if self.voice.config.hissy:
			if first:
				self.treble = (c_double * 4)()
			self.nv.nv_treble_cut(span.ptr, span.count, self.rate, self.treble)
		if self.voice.uses_noise:
			longest = max(120, round(250 * self.pause))
			span.count = min(span.count, self.nv.nv_cut_pauses(span.ptr, span.count, self.rate, longest))
		gain = self._gain(span, first, last)
		self.nv.nv_sonic_volume(self.sonic, self.volume * gain)
		self._push(span, flush=last, trim_start=first, trim_end=last)

	def _measure(self, ptr, count):
		"""(level of the speech, highest peak)"""
		rms, peak = c_float(), c_float()
		self.nv.nv_level(ptr, count, byref(rms), byref(peak))
		return rms.value, peak.value

	def _shape(self, ptr, count):
		"""The fuller sound, and its peaks gently limited. After trimming, which goes by the
		voice's own sound: a lifted breath would pass for speech."""
		if self.tone:
			self.nv.nv_voice_tone(ptr, count, self.rate, self.tone, self.engine.TARGET_RMS / self.gain, self.tone_state)
		if self.gain * self._measure(ptr, count)[1] > 0.97:
			self.nv.nv_limit(ptr, count, self.gain)

	def _gain(self, span, first, last):
		"""What brings the voice's speech to one level.

		A whole chunk stays within ±3 dB of its own level. A streamed piece takes
		the voice's long-term level alone, as its chunk's first piece found it: its
		own would make neighbouring pieces jump by up to 6 dB at the join (and
		amplify the hiss of one that is mostly pause), and one under a second does
		not move the long-term level either."""
		voice, target = self.voice, self.engine.TARGET_RMS
		whole = first and last
		rms, _peak = self._measure(span.ptr, span.count)
		speech = rms > 1e-4
		if speech and (whole or span.count >= self.rate):
			voice.level = rms if voice.level is None else 0.7 * voice.level + 0.3 * rms
		# No level known yet: this piece's own, never "already loud enough".
		level = voice.level or (rms if speech else target)
		if speech and whole:
			level = max(rms * 0.7071, min(rms * 1.4142, level))  # PiperAudio.passageLevel
		if first:
			self.gain = max(0.3, min(12.0, target / level))
		return self.gain

	def _push(self, span, flush=False, trim_start=True, trim_end=True):
		"""Float audio through libsonic to the player; None just flushes."""
		start = end = 0
		if span is not None:
			end = span.count
			if trim_start or trim_end:
				first, last = c_int(0), c_int(end)
				self.nv.nv_trim_speech(span.ptr, end, self.rate, int(self.voice.config.hissy), byref(first), byref(last))
				start, end = first.value if trim_start else 0, last.value if trim_end else end
			if end > start:
				self._shape(span.ptr + 4 * start, end - start)
			if trim_start or trim_end:
				_fade_edges(span.ptr, start, end, self.rate,
					fade_in=trim_start and (start > 0 or span.lead > 0), fade_out=trim_end and end < span.count,
					hissy_start=start > 0 and self.voice.config.hissy)
		n = max(0, end - start)
		got = self.nv.nv_sonic_process(self.sonic, span.ptr + 4 * start if n else None, n, int(flush),
			self.buf, len(self.buf))
		while got > 0:
			# A cancel stops NVDA's player; feeding it again would start it
			# again, so the rest of a chunk would still be heard after Control.
			if self.stopped():
				raise Stopped()
			if self.then is not None:
				# Known only now: what plays before the next chunk, without its silence.
				rest = n / self.rate * self.model_speed / self.speed - got / self.out_rate
				self._feed(bytes(memoryview(self.buf).cast("B")[: 2 * got]))
				then, self.then = self.then, None
				heard, self.engine.plays_until = self.engine.plays_until, self.engine.plays_until + max(0.0, rest)
				then()
				self.engine.plays_until = heard
			else:
				self._feed(bytes(memoryview(self.buf).cast("B")[: 2 * got]))
			got = self.nv.nv_sonic_process(self.sonic, None, 0, 0, self.buf, len(self.buf))


class _Load:
	"""A voice being loaded, or waiting for its turn."""

	def __init__(self, key):
		self.key = key
		self.voice = Future()
		self.asked = time.monotonic()
		self.wanted = True  # False: unloaded meanwhile, so it is closed as soon as it is open


class Engine:
	"""Loaded voices (a few, least recently used out) and speech for one player.

	Voices load on one background thread. self.lock is only ever held for a
	moment, so neither speech nor NVDA's own windows wait for a load."""

	KEEP = 4
	# eSpeak's own speech level at NVDA's default volume (tests/checkNatural.py measures both).
	TARGET_RMS = 0.15

	def __init__(self, dll, store, keep_phrases=True):
		self.nv = _bind(dll)
		self.store = store
		self.voices = OrderedDict()
		self.lock = threading.RLock()
		# Serialises whole speak() calls: one voice's speaker/noise/busy state
		# must never be mutated under another call's render.
		self._speak_lock = threading.RLock()
		self.runtime_loaded = False
		self._speaking = None  # the voice in use by speak()
		self._retired = []  # voices to close once it no longer speaks
		self._loading = None
		self._waiting = OrderedDict()  # key -> _Load, next first
		self._loader = None
		# 6 on a processor with more cores spoke 7% faster for a third more work.
		self.threads = max(1, min(4, (os.cpu_count() or 2) // 2))
		self.cache = PhraseCache(disk_dir=os.path.join(store.root, "phraseCache") if keep_phrases else None)
		self._pool = None
		self._ahead = None  # the start of the next text (_Ahead), from prepare() to prepared()
		self._preparing = {}  # what prepare() works on, until it is done -> its voice
		self.plays_until = 0.0  # when what the player was given has been heard (time.monotonic)
		self._sessions = {}

	# Sessions, shared by the voices of one model

	def _open_session(self, nv, model, threads, optimized, fold):
		"""Only called by the loader thread, so a session is never opened twice."""
		skey = (os.path.realpath(optimized or model), bool(fold))
		with self.lock:
			entry = self._sessions.get(skey)
			if entry is not None:
				entry[1] += 1
		if entry is None:
			entry = [Session(nv, model, threads, optimized, fold), 1]
			with self.lock:
				self._sessions[skey] = entry
		return _SessionHandle(entry[0], lambda: self._release_session(skey))

	def _release_session(self, skey):
		with self.lock:
			entry = self._sessions[skey]
			entry[1] -= 1
			if entry[1] > 0:
				return
			del self._sessions[skey]
		entry[0].close()

	@staticmethod
	def _session_id(voice):
		return id(getattr(voice.session, "_real", voice.session))

	def _distinct_models(self):
		return len({self._session_id(v) for v in self.voices.values()})

	def _executor(self):
		with self.lock:
			if self._pool is None:
				self._pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="espeakAdvanced.render")
			return self._pool

	# Loading

	def load_runtime(self):
		if self.runtime_loaded:
			return
		_load_cpp_library()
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

	def load(self, key, first=False, again=False):
		"""Load a voice in the background; returns its _Load.

		first: before the others that wait. again: its files changed, so load it
		even if it is loaded; the old one speaks until the new one is ready."""
		with self.lock:
			if not again:
				if key in self.voices:
					self.voices.move_to_end(key)
					done = _Load(key)
					done.voice.set_result(self.voices[key])
					return done
				if self._loading is not None and self._loading.key == key and self._loading.wanted:
					return self._loading
			load = self._waiting.get(key)
			if load is None:
				load = self._waiting[key] = _Load(key)
			if first:
				self._waiting.move_to_end(key, last=False)
			if self._loader is None:
				self._loader = threading.Thread(target=self._load_all, name="espeakAdvanced.load", daemon=True)
				self._loader.start()
			return load

	def voice(self, key):
		"""A loaded voice; blocks while it loads."""
		return self.load(key, first=True).voice.result()

	def reload(self, key):
		"""Load a voice again if it is loaded, as its files are new; returns its _Load, or None."""
		with self.lock:
			if key in self.voices or (self._loading is not None and self._loading.key == key):
				return self.load(key, again=True)

	def _load_all(self):
		while True:
			with self.lock:
				if not self._waiting:
					self._loader = None
					return
				_key, load = self._waiting.popitem(last=False)
				self._loading = load
			voice = error = None
			try:
				voice = self._open_voice(load.key)
			except BaseException as e:
				error = e
			with self.lock:
				self._loading = None
				if voice is not None and load.wanted:
					self._keep(load.key, voice)
				elif voice is not None:
					voice.close()
					error = NotLoaded(load.key)
			if error is None:
				load.voice.set_result(voice)
			else:
				load.voice.set_exception(error)

	def _open_voice(self, key):
		self.load_runtime()
		config = Config(key, self.store.config_path(key))
		cls = KINDS.get(config.kind)
		if cls is None:
			raise NaturalError(f"{key}: voices of kind {config.kind} are not supported")

		def files(name):
			# Only the vowel mark model may be missing: the voice speaks without it.
			find = self.store.optional_path if name == naturalText.Tashkeel.MODEL_FILE else self.store.path
			return find(key, name)

		return cls(self.nv, config, files, self.threads, opener=self._open_session)

	def _keep(self, key, voice):
		"""A voice that has loaded, in place of its old copy; the least recently used model out for it."""
		self._close(self.voices.pop(key, None))
		self.voices[key] = voice
		for old, candidate in list(self.voices.items())[:-1]:
			if self._distinct_models() <= self.KEEP:
				break
			# Closing one that shares its model with a voice in use frees nothing.
			if self._session_id(candidate) not in [self._session_id(v) for v in (voice, self._speaking) if v]:
				del self.voices[old]
				self._close(candidate)
				self.cache.forget(old, disk=False)

	def _close(self, voice):
		"""Close a voice no longer in voices; one that speaks, when it has finished. Whether it is closed."""
		if voice is None:
			return True
		if self._in_use(voice):
			self._retired.append(voice)
			return False
		voice.close()
		return True

	def _in_use(self, voice):
		return voice is self._speaking or any(voice is v for v in self._preparing.values())

	def _close_retired(self):
		with self.lock:
			retired, self._retired = self._retired, []
			for voice in retired:
				self._close(voice)

	def unpack_large(self, on):
		"""Whether tiny-voca models of any size run unpacked; the loaded ones are loaded anew."""
		limit = float("inf") if on else TinyVocaVoice.SMALL
		if TinyVocaVoice.unpacks_below == limit:
			return
		TinyVocaVoice.unpacks_below = limit
		with self.lock:
			keys = [k for k, v in self.voices.items() if isinstance(v, TinyVocaVoice)
				and os.path.getsize(v.files("model.onnx")) >= TinyVocaVoice.SMALL]
		for key in keys:
			self.load(key, again=True)

	def unload(self, key=None, terminating=False):
		"""Close a voice (every one when None). False when it is still open: speaking, or loading.

		terminating: natural voices are being switched off or the driver goes
		away, so what the cache holds stays on disk for the next time."""
		closed = True
		with self.lock:
			for waiting in [k for k in self._waiting if key in (None, k)]:
				self._waiting.pop(waiting).voice.set_exception(NotLoaded(waiting))
			if self._loading is not None and key in (None, self._loading.key):
				self._loading.wanted = False
				closed = False
			for k in [k for k in self.voices if key in (None, k)]:
				closed = self._close(self.voices.pop(k)) and closed
			if terminating and self._pool is not None:
				self._pool.shutdown(wait=False)
				self._pool = None
		self.cache.forget(key, disk=not terminating)
		if terminating:
			self.cache.close()
		return closed

	def unload_and_wait(self, key=None, seconds=10):
		"""unload(), and wait until it is closed, so that its files can go. Not on NVDA's main or speech thread."""
		deadline = time.monotonic() + seconds
		while not self.unload(key) or self._retired:
			if time.monotonic() > deadline:
				raise PermissionError(f"{key or 'a voice'} is still in use")
			time.sleep(0.05)

	def revive(self):
		"""Natural voices are switched on again after unload(terminating=True)."""
		self.cache.reopen()

	def speaking(self, key=None):
		"""Whether this voice (any one when None) speaks now."""
		voice = self._speaking
		return voice is not None and key in (None, voice.config.key)

	def stop(self):
		self.plays_until = 0.0
		self.nv.nv_stop()

	# The next text, rendered while this one plays

	def prepare(self, upcoming, stopped):
		"""Render the first chunk of upcoming() ahead: None, or (key, text, speed, noise, speaker,
		continuation) as speak() will be given them. On the speech thread, as eSpeak makes the phonemes."""
		request = upcoming() if upcoming is not None and self._ahead is None and not stopped() else None
		if request is None:
			return
		key, text, speed, noise, speaker, continuation = request
		work = object()
		with self.lock:
			voice = self.voices.get(key)
			if voice is None or voice.pocket:
				return
			manner = self._manner(voice, noise, speaker)
			if voice is self._speaking and manner != (voice.noise, voice.config.speaker):
				return
			self._preparing[work] = voice  # nobody closes it now

		def done():
			with self.lock:
				del self._preparing[work]
			self._close_retired()

		try:
			voice.noise, voice.config.speaker = manner
			reading = _Reading(self, voice, text, speed)
			chunks = reading.chunks(text, continuation)
			if chunks and not self.cache.has(reading.key(*chunks[0][:2])):
				self._ahead = _Ahead(reading, *chunks[0][:2], stopped)
		except Exception:  # switched off this moment, or a fault that speaking it will show
			pass
		if self._ahead is None:
			done()
		else:
			self._ahead.when_done(done)

	def prepared(self, key):
		"""What prepare() rendered, if it is this chunk; None: render it. Whatever else it was is given up."""
		ahead = self._ahead
		if ahead is None:
			return None
		if ahead.key != key:
			ahead.drop()
			self._ahead = None
			return None
		try:
			return ahead.result()
		except Exception:  # stopped, or a fault that rendering it again will show
			return None
		finally:
			self._ahead = None

	@staticmethod
	def _manner(voice, noise, speaker):
		"""(speaking style, speaker) a voice will really use."""
		c = voice.config
		num = c.num_speakers if isinstance(c.num_speakers, int) else 1
		return tuple(noise), speaker if isinstance(speaker, int) and 0 <= speaker < max(1, num) else c.default_speaker

	# Speech

	def _loaded(self, key, wait, stopped):
		"""key's voice, asking for it if it is not loaded; NotLoaded when that takes more than wait seconds."""
		load = self.load(key, first=True)
		while True:
			if stopped():
				raise Stopped()
			# Counted from when it was asked for: a slow load holds up speech once, not every phrase.
			left = 0.02 if wait is None else load.asked + wait - time.monotonic()
			try:
				return load.voice.result(timeout=max(0.0, min(0.02, left)))
			except FutureTimeout:
				if load.voice.done():  # an error of the load itself
					raise
				if left <= 0:
					raise NotLoaded(key) from None

	def speak(self, key, text, out_rate, speed, pitch, volume, feed, stopped, noise=(1.0, 1.0), speaker=None,
			continuation=False, pause_scale=100, wait=None, fuller=False, upcoming=None):
		"""Render text with a voice, feeding 16-bit PCM at out_rate to feed(bytes).

		speed: 1 = the voice's normal pace (eSpeak's 175 words a minute); the
		model does what it can and libsonic the rest, with pitch and volume.
		noise: the speaking style's noise multipliers; speaker: a multi-speaker
		voice's chosen speaker (None: the voice's default); wait: how many seconds
		the voice may take to load (None: as many as it needs); fuller: the
		"Fuller voice sound", for voices with measured numbers ("tone" in the catalog);
		upcoming: gives the text after this one, for prepare().
		"""
		with self._speak_lock:
			while True:
				voice = self._loaded(key, wait, stopped)
				with self.lock:
					if self.voices.get(key) is voice:  # else unloaded or replaced this very moment
						self._speaking = voice
						break
			try:
				# From here to the end a stop also covers runs not started yet;
				# one that came earlier shows in stopped().
				self.nv.nv_speaking(1)
				if stopped():
					raise Stopped()
				c = voice.config
				manner = self._manner(voice, noise, speaker)
				if manner != (voice.noise, c.speaker):
					self.prepared(None)
					voice.noise, c.speaker = manner
				# Measured on the default speaker, so only for that one
				tone = self.store.voices.get(key, {}).get("tone") if fuller and c.speaker == c.default_speaker else None
				self._speak(voice, text, out_rate, speed, pitch, volume, feed, stopped,
					continuation=continuation, pause_scale=pause_scale, tone=tone, upcoming=upcoming)
			finally:
				self.nv.nv_speaking(0)
				with self.lock:
					self._speaking = None
				self._close_retired()

	def _speak(self, voice, text, out_rate, speed, pitch, volume, feed, stopped,
			continuation=False, pause_scale=100, tone=None, upcoming=None):
		utterance = _Utterance(self, voice, text, out_rate, speed, pitch, volume, feed, stopped, pause_scale, tone, upcoming)
		try:
			utterance.run(text, continuation)
		finally:
			utterance.close()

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
