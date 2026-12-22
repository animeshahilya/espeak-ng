# eSpeak NG Advanced for NVDA: shared natural-text, number, and phonology rules.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""Android-parity text and phonemization helpers:
- Tashkeel: Arabic vowel-mark restoration before eSpeak (Tashkeel.java)
- Spellout: CLDR number-word rules for 'text' voices (Spellout.java + PiperEngine.numberWords)
- LithuanianPhonemes: Lithuanian accenting & vocative rules (LithuanianPhonemes.java)
- PhrasePauses: long unpunctuated English/Hindi phrase pauses (PhrasePauses.java)
- HinglishReader: Romanized Hindi -> Devanagari (HinglishReader.java)
"""

import os
import re
import threading

_HERE = os.path.dirname(os.path.abspath(__file__))


def find_data_dir(hint=None):
	"""Locate directory containing numbers/, lithuanian/, and hinglish/ tables."""
	candidates = []
	if hint:
		candidates.append(hint)
	candidates.extend([
		os.path.join(os.path.dirname(_HERE), "espeak-ng-data"),
		os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(_HERE)))), "android", "data"),
	])
	for root in candidates:
		if root and os.path.isdir(os.path.join(root, "numbers")):
			return root
	return None


# ---- Arabic Tashkeel (Tashkeel.java, MIT libtashkeel port) ----


class Tashkeel:
	MODEL_FILE = "tashkeel.ort"
	MAX_CHARS = 315
	PAD_ID = 0
	UNK_ID = 1
	INVALID_ID = 8

	INPUT = {
		0x0009: 8, 0x0020: 28, 0x00a0: 84, 0x00ab: 74, 0x00ad: 40, 0x00b0: 5, 0x00b4: 110,
		0x00bb: 30, 0x03ad: 69, 0x03af: 112, 0x03b1: 47, 0x03b3: 80, 0x03b5: 7, 0x03b8: 51,
		0x03b9: 36, 0x03ba: 35, 0x03bc: 54, 0x03bd: 63, 0x03bf: 114, 0x03c0: 116, 0x03c1: 26,
		0x03c3: 27, 0x03c4: 78, 0x03c5: 20, 0x03c7: 14, 0x03c8: 12, 0x03c9: 89, 0x03cc: 77,
		0x03ce: 103, 0x05d5: 64, 0x061b: 17, 0x061f: 101, 0x0621: 120, 0x0622: 15, 0x0623: 73,
		0x0624: 50, 0x0625: 119, 0x0626: 56, 0x0627: 68, 0x0628: 118, 0x0629: 107, 0x062a: 22,
		0x062b: 71, 0x062c: 59, 0x062d: 86, 0x062e: 19, 0x062f: 104, 0x0630: 97, 0x0631: 65,
		0x0632: 92, 0x0633: 82, 0x0634: 18, 0x0635: 75, 0x0636: 111, 0x0637: 93, 0x0638: 11,
		0x0639: 95, 0x063a: 24, 0x0640: 9, 0x0641: 46, 0x0642: 38, 0x0643: 72, 0x0644: 29,
		0x0645: 48, 0x0646: 81, 0x0647: 49, 0x0648: 6, 0x0649: 39, 0x064a: 70, 0x066a: 91,
		0x0670: 45, 0x0671: 67, 0x06cc: 105, 0x06d2: 37, 0x06f5: 109, 0x06f7: 106, 0x06f8: 10,
		0x200b: 52, 0x200d: 31, 0x200e: 117, 0x200f: 60, 0x2013: 42, 0x2018: 34, 0x2019: 41,
		0x201c: 55, 0x201d: 85, 0x2022: 62, 0x2026: 23, 0x202b: 94, 0x202c: 108, 0x2030: 115,
		0xfb90: 53, 0xfd3e: 44, 0xfd3f: 25, 0xfe81: 16, 0xfe82: 96, 0xfe83: 87, 0xfe84: 61,
		0xfe87: 57, 0xfe88: 58, 0xfe8b: 100, 0xfe8c: 90, 0xfe91: 32, 0xfe92: 113, 0xfe94: 76,
		0xfed3: 33, 0xfedb: 13, 0xfedf: 99, 0xfee0: 66, 0xfee3: 43, 0xfee7: 102, 0xfef4: 88,
		0xfef5: 83, 0xfef7: 98, 0xfef9: 21, 0xfefb: 79,
	}

	OUTPUT = {
		4: "\u0640", 5: "\u064e", 6: "\u064f\u0651", 7: "\u064e\u0651",
		9: "\u0650\u0651", 10: "\u0651", 11: "\u0652\u0651", 12: "\u0651\u064d",
		13: "\u0651\u0650", 14: "\u064d\u0651", 15: "\u064c\u0651", 16: "\u0651\u064e",
		17: "\u064f", 18: "\u0651\u064c", 19: "\u0651\u064b", 20: "\u0652",
		21: "\u064d", 22: "\u0650", 23: "\u0651\u064f", 24: "\u064b\u0651",
		25: "\u064c", 26: "\u064b", 27: "\u0651\u0651",
	}

	@staticmethod
	def is_vowelled(text):
		return any(0x064B <= ord(c) <= 0x0652 for c in text)

	@classmethod
	def window_end(cls, text, start):
		limit = min(len(text), start + cls.MAX_CHARS)
		if limit == len(text):
			return limit
		for i in range(limit, start + cls.MAX_CHARS // 2, -1):
			if text[i - 1] in (" ", "\n"):
				return i
		return limit

	@classmethod
	def apply(cls, session, make_tensor, float_type, text):
		"""Add Arabic vowel marks using an open tashkeel ONNX session, or return text unchanged."""
		if not text or not session or cls.is_vowelled(text):
			return text
		try:
			in_name = session.inputs[0] if session.inputs else "embedding_7_input"
			out_name = session.outputs[0]
			out = []
			start = 0
			n = len(text)
			while start < n:
				end = cls.window_end(text, start)
				win_len = end - start
				ids = [float(cls.INPUT.get(ord(text[i]), cls.UNK_ID)) for i in range(start, end)]
				if win_len < cls.MAX_CHARS:
					ids.extend([float(cls.PAD_ID)] * (cls.MAX_CHARS - win_len))
				res = session.run({in_name: make_tensor(float_type, ids, [1, cls.MAX_CHARS])}, [out_name])
				t = res[out_name]
				shape, _tp, _ptr, _cnt = t.info()
				probs = t.floats()
				classes = shape[-1] if shape else 28
				for idx in range(win_len):
					out.append(text[start + idx])
					base = idx * classes
					if base + classes <= len(probs):
						row = probs[base: base + classes]
						best = max(range(len(row)), key=row.__getitem__)
						if best != cls.UNK_ID and best != cls.INVALID_ID:
							mark = cls.OUTPUT.get(best)
							if mark:
								out.append(mark)
				start = end
			return "".join(out)
		except Exception:
			return text


# ---- CLDR Number Words (Spellout.java + English fallback) ----


class Spellout:
	"""Whole non-negative integers as words from CLDR RBNF rules."""

	def __init__(self, description):
		self.sets = {}
		self.point = None  # the word for the decimal point
		current = None
		for chunk in description.split(";"):
			s = chunk.strip()
			if s.startswith("%"):
				colon = s.find(":")
				if colon < 0:
					continue
				current = []
				self.sets[s[:colon]] = current
				s = s[colon + 1:].strip()
			colon = s.find(":")
			if current is None or colon <= 0:
				continue
			key = s[:colon]
			text = s[colon + 1:].strip()
			if key == "x.x" and text.startswith("<<") and text.endswith(">>") and len(text) > 4:
				self.point = text[2:-2].strip()
				continue
			slash = key.find("/")
			try:
				base = int(key if slash < 0 else key[:slash])
				radix = 10 if slash < 0 else int(key[slash + 1:])
			except ValueError:
				continue
			if radix <= 0:
				continue
			d = 1
			while base > 0 and d <= base // radix:
				d *= radix
			open_b = text.find("[")
			close_b = text.find("]")
			if open_b < 0 or close_b < open_b or base == 0:
				current.append((base, d, text))
				continue
			inside = text[open_b + 1: close_b]
			bar = inside.find("|")
			head = text[:open_b]
			tail = text[close_b + 1:]
			opt_exact = "" if bar < 0 else inside[bar + 1:]
			opt_above = inside if bar < 0 else inside[:bar]
			current.append((base, d, head + opt_exact + tail))
			current.append((base + 1, d, head + opt_above + tail))

	def format(self, n, rule_set="%spellout-numbering"):
		rules = self.sets.get(rule_set)
		if rules is None or n < 0:
			return None
		return self._format(n, rules)

	def _format(self, n, rules):
		i = len(rules) - 1
		while i > 0 and rules[i][0] > n:
			i -= 1
		base, divisor, t = rules[i]
		if i > 0 and ">" in t and n % divisor == 0 and base % divisor != 0:
			base, divisor, t = rules[i - 1]
		out = []
		p = 0
		length = len(t)
		while p < length:
			c = t[p]
			if c not in ("<", ">", "="):
				out.append(c)
				p += 1
				continue
			end = t.find(c, p + 1)
			if end < 0:
				out.append(c)
				p += 1
				continue
			name = t[p + 1: end]
			p = end + 1
			value = n // divisor if c == "<" else (n % divisor if c == ">" else n)
			if name.startswith("%"):
				out.append(self._format(value, self.sets[name]))
			elif not name:
				out.append(self._format(value, rules))
			else:
				out.append(str(value))
		return "".join(out)


_EN_ONES = (
	"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
	"ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen",
)
_EN_TENS = ("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
_EN_SCALES = ((10**12, "trillion"), (10**9, "billion"), (10**6, "million"), (1000, "thousand"), (100, "hundred"))


def _english_words(n):
	if n < 0:
		return "minus " + _english_words(-n)
	if n < 20:
		return _EN_ONES[n]
	if n < 100:
		q, r = divmod(n, 10)
		return _EN_TENS[q] + ("" if r == 0 else " " + _EN_ONES[r])
	for scale, label in _EN_SCALES:
		if n >= scale:
			q, r = divmod(n, scale)
			head = _english_words(q) + " " + label
			return head if r == 0 else head + " " + _english_words(r)
	return str(n)


_HINDI_NUMBERS = frozenset({"bho", "bh", "brx", "doi", "hne", "mag", "mai", "sa"})
_DIGITS_RE = re.compile(r"(\d+(?:,\d{2,3})*)((?:\.\d+)*)")
_WS_RUN_RE = re.compile(r"\s+")
_NUMBER_CACHE = {}
_NUMBER_LOCK = threading.Lock()


def number_words(language, data_dir=None):
	"""Return callable expanding integers inside text for a 'text' voice language, or None."""
	if not language:
		return None
	base = language.lower().replace("-", "_").split("_")[0]
	key = (base, data_dir)
	with _NUMBER_LOCK:
		if key in _NUMBER_CACHE:
			return _NUMBER_CACHE[key]
	fmt = None
	point = None
	root = None
	if base == "en":
		fmt, point = _english_words, "point"
	else:
		rule_lang = "hi" if base in _HINDI_NUMBERS else base
		root = find_data_dir(data_dir)
		if root:
			path = os.path.join(root, "numbers", f"{rule_lang}.txt")
			if os.path.isfile(path):
				try:
					with open(path, encoding="utf-8") as f:
						sp = Spellout(f.read())
					if "%spellout-numbering" in sp.sets:
						fmt = lambda n, _sp=sp: _sp.format(n, "%spellout-numbering")
						point = sp.point
				except Exception:
					fmt = None
	if fmt is None:
		# Cache the failure only once the data was there to fail: a lookup
		# that ran before the data dir existed must not disable number
		# words for the whole process.
		if root is not None or base == "en":
			with _NUMBER_LOCK:
				_NUMBER_CACHE[key] = None
		return None

	def expand(text):
		if text is None:
			return None
		changed = False

		def words(number):
			nonlocal changed
			raw = number.replace(",", "")
			if len(raw) > 15:
				return None
			try:
				w = fmt(int(raw))
			except Exception:
				return None
			if not w or any(ch.isdigit() for ch in w):
				return None
			changed = True
			return w

		def sub(m):
			# "3.5" has a point; "1.2.3" (a version, a date) is numbers with dots between.
			rest = m.group(2).split(".")[1:]
			if len(rest) == 1 and point:
				said = [words(m.group(1))] + [words(d) for d in rest[0]]
				if None not in said:
					return " " + " ".join([said[0], point] + said[1:]) + " "
			return " " + " . ".join(words(n) or n for n in [m.group(1)] + rest) + " "

		out = _DIGITS_RE.sub(sub, text)
		return _WS_RUN_RE.sub(" ", out).strip() if changed else text

	with _NUMBER_LOCK:
		_NUMBER_CACHE[key] = expand
	return expand


# ---- Lithuanian Phonemes (LithuanianPhonemes.java) ----


class LithuanianPhonemes:
	ACUTE = "ˈ"
	CIRCUMFLEX = "ˌ"
	STRESS_MARKS = "ˈˌˋ"
	IPA_VOWELS = "aeiouɑɐɔɛɪʊæøɘəɜ"
	LENGTH = "ː"
	CONSONANT_MODIFIERS = "ʲʷʰ̩"
	WORD_CLEAN = re.compile(r"[^a-zA-ZąčęėįšųūžĄČĘĖĮŠŲŪŽ0-9]")
	KEEP_PUNCT = ".,!?:;"
	PLAIN = str.maketrans("ąčęėįšųūžĄČĘĖĮŠŲŪŽ", "aceeisuuzACEEISUUZ")
	VOCATIVE_OPENERS = ",:-–—"
	VOCATIVE_CLOSERS = ",.!?…"

	_shared = None
	_lock = threading.Lock()

	def __init__(self, dictionary, letters, letter_prefixes, vocatives):
		self.dictionary = dictionary
		self.letters = letters
		self.letter_prefixes = letter_prefixes
		self.vocatives = vocatives
		self._word_cache = {}

	@classmethod
	def shared(cls, data_dir=None):
		if cls._shared is not None:
			return cls._shared
		with cls._lock:
			if cls._shared is not None:
				return cls._shared
			root = find_data_dir(data_dir)
			if not root:
				return None
			lt_dir = os.path.join(root, "lithuanian")
			try:
				with open(os.path.join(lt_dir, "lt_kirciai.tsv"), encoding="utf-8") as fk, \
					open(os.path.join(lt_dir, "lt_raides.tsv"), encoding="utf-8") as fr, \
					open(os.path.join(lt_dir, "lt_kreipiniai.tsv"), encoding="utf-8") as fv:
					dictionary = {}
					for line in fk:
						if line.startswith("#"):
							continue
						p = line.rstrip("\r\n").split("\t")
						if len(p) not in (3, 4) or len(p[2]) != 1 or p[2] not in cls.STRESS_MARKS:
							continue
						try:
							dictionary[p[0]] = (int(p[3] if len(p) == 4 else p[1]), p[2])
						except ValueError:
							pass
					letters, prefixes = {}, {}
					for line in fr:
						if line.startswith("#"):
							continue
						p = line.rstrip("\r\n").split("\t")
						if len(p) < 2 or not p[1]:
							continue
						letter = p[0].lower()
						letters[letter] = p[1]
						prefixes[letter] = [s for s in p[2].split(",") if s] if len(p) > 2 else []
					vocatives = set()
					for line in fv:
						if line.startswith("#"):
							continue
						w = line.rstrip("\r\n").split("\t")[0].strip().lower()
						if w:
							vocatives.add(w.translate(cls.PLAIN))
					cls._shared = cls(dictionary, letters, prefixes, vocatives)
			except OSError:
				return None
			return cls._shared

	@classmethod
	def vowel_groups(cls, ipa):
		groups = []
		i = 0
		n = len(ipa)
		while i < n:
			if ipa[i] in cls.IPA_VOWELS:
				start = i
				while i + 1 < n and (ipa[i + 1] in cls.IPA_VOWELS or ipa[i + 1] == cls.LENGTH):
					i += 1
				groups.append(start)
			i += 1
		return groups

	@classmethod
	def place_accent(cls, ipa, group, mark):
		clean = "".join(ch for ch in ipa if ch not in cls.STRESS_MARKS)
		groups = cls.vowel_groups(clean)
		if group < 0 or group >= len(groups):
			return ipa
		i = groups[group] - 1
		while i >= 0 and clean[i] in cls.CONSONANT_MODIFIERS:
			i -= 1
		if i >= 0 and clean[i] not in cls.IPA_VOWELS and clean[i] not in (" ", cls.LENGTH):
			i -= 1
		boundary = i + 1
		j = i
		while j >= 0 and clean[j] not in cls.IPA_VOWELS and clean[j] != " ":
			j -= 1
		if j < 0 or clean[j] == " ":
			boundary = j + 1
		return clean[:boundary] + mark + clean[boundary:]

	@classmethod
	def vocative_accent(cls, ipa):
		accented = cls.place_accent(ipa, 0, cls.ACUTE)
		groups = cls.vowel_groups(accented)
		if not groups:
			return accented
		start = groups[0]
		end = start
		while end + 1 < len(accented) and (accented[end + 1] in cls.IPA_VOWELS or accented[end + 1] == cls.LENGTH):
			end += 1
		if end != start:
			return accented
		return accented[:end + 1] + cls.LENGTH + cls.LENGTH + accented[end + 1:]

	def letter_ipa(self, word, next_word):
		key = word.lower()
		ipa = self.letters.get(key)
		if ipa is None:
			return None
		nxt = next_word.lower()
		for prefix in self.letter_prefixes.get(key, ()):
			if nxt.startswith(prefix):
				return None
		return ipa

	def word(self, w, espeak_word):
		key = w.lower()
		cached = self._word_cache.get(key) if key else None
		if cached is not None:
			return cached
		ipa = (espeak_word(w) or "").strip().replace("ʂ", "s")
		entry = self.dictionary.get(key)
		if entry is None:
			if not any(ch in self.STRESS_MARKS for ch in ipa):
				groups = self.vowel_groups(ipa)
				if groups:
					p = groups[0]
					ipa = ipa[:p] + self.ACUTE + ipa[p:]
			out = ipa
		else:
			out = self.place_accent(ipa, entry[0], entry[1])
		if key and len(self._word_cache) < 2048:
			self._word_cache[key] = out
		return out

	def _is_vocative(self, words, tokens, i):
		if not self.vocatives or words[i].lower().translate(self.PLAIN) not in self.vocatives:
			return False
		opened = i == 0 or tokens[i - 1].rstrip()[-1:] in self.VOCATIVE_OPENERS
		closed = i == len(tokens) - 1 or tokens[i].rstrip()[-1:] in self.VOCATIVE_CLOSERS
		return opened and closed

	def sentence(self, text, espeak_word):
		tokens = text.strip().split()
		if not tokens:
			return ""
		words = [self.WORD_CLEAN.sub("", t) for t in tokens]
		pieces = []
		for i, tok in enumerate(tokens):
			punct = "".join(ch for ch in tok if ch in self.KEEP_PUNCT)
			if not words[i]:
				if punct and pieces:
					pieces[-1] += punct
				continue
			override = self.letter_ipa(words[i], words[i + 1] if i + 1 < len(words) else "")
			ipa = override if override is not None else self.word(words[i], espeak_word)
			if override is None and self._is_vocative(words, tokens, i):
				ipa = self.vocative_accent(ipa)
			pieces.append(ipa + punct)
		return " ".join(pieces)


# ---- Phrase Pauses (PhrasePauses.java) ----


_PHRASE_EN = frozenset({
	"and", "but", "or", "because", "which", "who", "whose", "where", "when", "while",
	"although", "though", "unless", "until", "since", "so", "if", "whereas",
})
_PHRASE_HI = frozenset({
	"और", "लेकिन", "परन्तु", "परंतु", "किन्तु", "मगर", "कि", "क्योंकि",
	"जो", "जब", "जहाँ", "जहां", "तो", "अगर", "यदि", "ताकि", "जबकि",
})
_PAUSE_CHARS = ",.;:!?।॥"


def phrase_pauses(text, lang):
	"""Insert short comma pauses in long unpunctuated English/Hindi stretches."""
	if not text or not lang:
		return text
	base = lang.lower().replace("-", "_").split("_")[0]
	if base == "en":
		words_set, lower = _PHRASE_EN, True
	elif base == "hi":
		words_set, lower = _PHRASE_HI, False
	else:
		return text
	bounds = [(m.start(), m.end()) for m in re.finditer(r"\S+", text)]
	if len(bounds) < 8:  # MIN_WORDS_BEFORE(4) + MIN_WORDS_AFTER(3) + 1
		return text
	since = 0
	shift = 0
	out = list(text)
	n = len(bounds)
	for k, (ws, we) in enumerate(bounds):
		if k > 0 and "\n" in text[bounds[k - 1][1]:ws]:
			since = 0
		w = text[ws:we]
		key = w.lower() if lower else w
		if since >= 4 and key in words_set:
			until = 0
			for j in range(k, min(n, k + 4)):
				until += 1
				if text[bounds[j][1] - 1] in _PAUSE_CHARS:
					break
			if until >= 4:
				at = bounds[k - 1][1] + shift
				out.insert(at, ",")
				shift += 1
				since = 0
		since += 1
		if text[we - 1] in _PAUSE_CHARS:
			since = 0
	return "".join(out) if shift else text


# ---- Sentences without a space (TextPreprocessor.separateIndicSentences) ----

_INDIC = "[\u0900-\u0963\u0970-\u0dff]"
_INDIC_SENTENCE_JOIN = re.compile("(" + _INDIC + "+)([.!?]+)(?=" + _INDIC + r"+(\.?))")
_SHORT_ENDINGS = frozenset("है हैं हूँ हूं हो था थी थे थीं दो लो".split())


def _syllables(word):
	"""Letters that carry a vowel: a consonant with a virama after it does not."""
	return sum(
		ch.isalpha() and not (after == "\u0dca" or (after <= "\u0d7f" and ord(after) & 0x7F == 0x4D))
		for ch, after in zip(word, word[1:] + " ")
	)


def separate_indic_sentences(text):
	"""Puts the space back after a sentence's end in Indian scripts ("వెళ్ళాను.తర్వాత"),
	where eSpeak would read on without a pause; initials (one syllable) stay."""

	def spaced(m):
		if m[2] == ".":
			n = _syllables(m[1])
			if (m[3] and n < 3) or (n < 2 and m[1] not in _SHORT_ENDINGS):
				return m[0]
		return m[0] + " "

	return _INDIC_SENTENCE_JOIN.sub(spaced, text)


# ---- Hinglish Reader (HinglishReader.java) ----


class HinglishReader:
	_hindi = None
	_shared = None
	_grammar = frozenset()
	_lock = threading.Lock()
	_GLUE = frozenset("0123456789_@/\\#=&")
	_SENT_RE = re.compile(r"[^.!?\r\n।॥؟۔。？！‽]+[.!?\r\n।॥؟۔。？！‽]?")
	_WORD_RE = re.compile(r"[A-Za-z]+")

	@classmethod
	def _load(cls, data_dir=None):
		if cls._hindi is not None:
			return cls._hindi, cls._shared
		with cls._lock:
			if cls._hindi is not None:
				return cls._hindi, cls._shared
			hindi, shared, grammar = {}, {}, set()
			root = find_data_dir(data_dir)
			if root is None:
				# No data yet (startup race): do not cache the empty tables
				# for the process life; the next call retries.
				return hindi, shared
			path = os.path.join(root, "hinglish", "hi.tsv")
			if os.path.isfile(path):
				try:
					with open(path, encoding="utf-8") as f:
						for line in f:
							parts = line.rstrip("\r\n").split("\t")
							if len(parts) >= 3 and parts[0] and parts[1]:
								(shared if parts[2].startswith("1") else hindi)[parts[0]] = parts[1]
								if parts[2].startswith("2"):
									grammar.add(parts[0])
				except OSError:
					pass
			cls._grammar = grammar
			cls._hindi, cls._shared = hindi, shared
			return hindi, shared

	@classmethod
	def _is_hindi(cls, seg, hindi, shared):
		"""By its grammar words; names and borrowed words in the list prove nothing (HinglishReader.isHindi)."""
		proof = hindi_words = other_words = words = 0
		all_capitalised = True
		for m in cls._WORD_RE.finditer(seg):
			tok = m.group(0)
			if len(tok) >= 2 and tok.isupper():
				continue
			capitalised = tok[0].isupper()
			name = capitalised and words > 0
			words += 1
			all_capitalised = all_capitalised and capitalised
			k = tok.lower()
			if k in cls._grammar:
				proof += 1
			elif not name and k in hindi:
				hindi_words += 1
			elif not name and k not in shared:
				other_words += 1
		if words < 2:
			return False
		if all_capitalised:
			return proof >= 2
		if proof:
			return proof + hindi_words >= other_words
		return hindi_words >= 3 and hindi_words > other_words

	@classmethod
	def process(cls, text, data_dir=None):
		if not text or not any(("A" <= c <= "Z" or "a" <= c <= "z") for c in text):
			return text
		hindi, shared = cls._load(data_dir)
		if not hindi:
			return text
		out = []
		prev_end = 0
		for sent_m in cls._SENT_RE.finditer(text):
			# The regex matches at most one trailing mark; anything between
			# matches (the extra dots of "...", doubled "!") is kept as-is
			# instead of being dropped.
			out.append(text[prev_end:sent_m.start()])
			prev_end = sent_m.end()
			seg = sent_m.group(0)
			if not cls._is_hindi(seg, hindi, shared):
				out.append(seg)
				continue

			def word(m, seg=seg):
				tok = m.group(0)
				if len(tok) >= 2 and tok.isupper():
					return None
				s_i, e_i = m.start(), m.end()
				if (s_i > 0 and seg[s_i - 1] in cls._GLUE) or (e_i < len(seg) and seg[e_i] in cls._GLUE):
					return None
				k = tok.lower()
				return hindi.get(k) or shared.get(k)

			# A name of several words is read by one voice: whole or not at all.
			keep = set()
			name = []
			for m in [*cls._WORD_RE.finditer(seg), None]:
				part = (
					m is not None
					and m.group(0)[0].isupper()
					and not (len(m.group(0)) >= 2 and m.group(0).isupper())
					and m.group(0).lower() not in cls._grammar
				)
				if name and not (part and seg[name[-1].end():m.start()] == " "):
					if len(name) > 1 and any(word(n) is None for n in name):
						keep.update(n.start() for n in name)
					name = []
				if part:
					name.append(m)

			def repl(m):
				return m.group(0) if m.start() in keep else word(m) or m.group(0)

			out.append(cls._WORD_RE.sub(repl, seg))
		out.append(text[prev_end:])
		return "".join(out) if out else text
