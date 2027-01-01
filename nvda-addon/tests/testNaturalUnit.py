"""Offline unit tests for eSpeak NG Advanced's NVDA natural-voice helpers.

64-bit Python, no NVDA or network required:

	python tests/testNaturalUnit.py
"""

import json
import os
import re
import sys
import tempfile
import threading
import time
import types
import unittest
import zipfile
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
PACKAGE = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers", "espeakAdvanced")
sys.path.insert(0, PACKAGE)

import natural  # noqa: E402
import naturalStore  # noqa: E402


def make_engine(nv, root=None):
	"""An Engine on a stand-in for the DLL."""
	with mock.patch.object(natural, "_bind", lambda dll: dll):
		return natural.Engine(nv, type("Store", (), {"root": root, "runtime": "ort.dll"})(), keep_phrases=root is not None)


class LanguageScriptTests(unittest.TestCase):
	def test_family_aliases(self):
		self.assertEqual("no", natural.family("nb"))
		self.assertEqual("no", natural.family("nb-NO"))
		self.assertEqual("no", natural.family("nn"))
		self.assertEqual("zh", natural.family("cmn"))
		self.assertEqual("zh", natural.family("cmn-Hans"))
		self.assertEqual("id", natural.family("in-ID"))
		self.assertEqual("he", natural.family("iw"))
		self.assertEqual("tl", natural.family("fil"))

	def test_script_runs_keep_native_scripts(self):
		self.assertEqual([("sr", "Здраво свима")], natural.script_runs("Здраво свима", "sr"))
		self.assertEqual([("sr", "Zdravo svima")], natural.script_runs("Zdravo svima", "sr"))
		self.assertEqual([("ja", "東京に行った")], natural.script_runs("東京に行った", "ja"))
		self.assertEqual([("ko", "韓國어 공부")], natural.script_runs("韓國어 공부", "ko"))
		self.assertEqual([("ps", "سلام نړۍ")], natural.script_runs("سلام نړۍ", "ps"))
		self.assertEqual([("he", "שלום"), ("en", " world")], natural.script_runs("שלום world", "he"))
		self.assertEqual([("th", "สวัสดี"), ("en", " OK")], natural.script_runs("สวัสดี OK", "th"))

	def test_runs_are_the_apps(self):
		"""One list of texts for the app (LanguageRunsTest) and the add-on."""
		path = os.path.join(os.path.dirname(HERE), "..", "android", "test", "resources", "language_runs.tsv")
		with open(path, encoding="utf-8") as f:
			for line in f:
				if line.startswith("#"):
					continue
				speaking, latin, parts = line.rstrip("\n").split("\t")
				parts = [tuple(p.split(":", 1)) for p in parts.split("|")]
				runs = natural.script_runs("".join(t for _l, t in parts), speaking, detect_latin=latin == "1")
				self.assertEqual(parts, runs)

	def test_language_tables_are_the_apps(self):
		import naturalLanguageData as data
		folder = os.path.join(os.path.dirname(HERE), "..", "android", "src", "com", "animeshahilya", "espeakng", "text")
		with open(os.path.join(folder, "LanguageRuns.java"), encoding="utf-8") as f:
			java = re.sub(r'"\s*\+\s*"', "", re.sub(r"//[^\n]*", "", f.read()))
		for letters in [t for table in data.LETTERS.values() for _w, _c, t in table] + list(data.NOT_WRITTEN.values()):
			self.assertIn(f':{letters}"', java)
		for words in data.WORDS.values():
			self.assertTrue(any(words == set(t.split()) for t in re.findall(r'"\w{3}:([^"]*)"', java)))
		with open(os.path.join(folder, "LatinLanguageDetector.java"), encoding="utf-8") as f:
			java = re.sub(r"//[^\n]*", "", f.read())
		lists = [set(re.findall(r'"([^"]+)"', t)) for t in re.findall(r"new String\[\] \{(.*?)\}", java, re.S)]
		self.assertEqual(sorted(map(sorted, lists)), sorted(map(sorted, data.LATIN.values())))
		lists = [set(re.findall(r'"([^"]+)"', t)) for t in re.findall(r'alsoEnglish\("\w+",(.*?)\);', java, re.S)]
		self.assertEqual(sorted(map(sorted, lists)), sorted(map(sorted, data.ALSO_ENGLISH.values())))


class DoubledStopsTests(unittest.TestCase):
	# Same cases as PiperPhonemesTest.teluguTamilLongStopsReachVoicesDoubled.
	NEW = "S\x1f0\x1f4\x1f\u02c8ik\u02d0a\u0256a b\u02c8ud\u02b0\u02d0i p\u02c8a\u02d0d\u0289\u0261a\u02d0p\u02d0\u0289"
	OLD = "S\x1f0\x1f4\x1f\u02c8ikka\u0256a b\u02c8udd\u02b0i p\u02c8a\u02d0d\u0289\u0261a\u02d0pp\u0289"

	def test_telugu_tamil_doubled(self):
		self.assertEqual(natural.doubled_stops("te", self.NEW), self.OLD)
		self.assertEqual(natural.doubled_stops("ta", self.NEW), self.OLD)

	def test_other_languages_unchanged(self):
		self.assertEqual(natural.doubled_stops("kn", self.NEW), self.NEW)
		self.assertEqual(natural.doubled_stops("hi", self.NEW), self.NEW)
		self.assertIsNone(natural.doubled_stops("te", None))


class SentenceChunksTests(unittest.TestCase):
	def test_abbreviations_and_decimals_not_split(self):
		sentences = natural.text_sentences("Dr. Smith paid Rs. 3.5 million in U.S. dollars! Next?")
		self.assertEqual(
			["Dr. Smith paid Rs. 3.5 million in U.S. dollars!", "Next?"],
			sentences,
		)

	def test_sentence_chunks_respect_budgets_and_commas(self):
		text = "Dr. Smith went home. U.S. news was brief."
		self.assertEqual([(text, True)], natural.sentence_chunks(text, 1.0))

		long_text = (
			"When the morning train finally reached the central station near the river, "
			"passengers stepped onto the platform and hurried toward the main exit gates."
		)
		chunks = natural.sentence_chunks(long_text, 1.0)
		self.assertGreater(len(chunks), 1)
		self.assertFalse(chunks[0][1])
		self.assertTrue(chunks[-1][1])


class ConfigAndStoreTests(unittest.TestCase):
	def test_voice_quirk_flags_and_hop_length(self):
		with tempfile.TemporaryDirectory() as d:
			cfg_path = os.path.join(d, "cfg.json")
			with open(cfg_path, "w", encoding="utf-8") as f:
				json.dump({"audio": {"sample_rate": 22050, "hop_length": 512}, "phoneme_type": "espeak",
					"espeak": {"voice": "en-gb"}}, f)
			self.assertEqual("en", natural.Config("en_GB-x-medium", cfg_path).espeak_voice)  # eSpeak has no "en-gb"
			priya = natural.Config("en_IN-priya-medium", cfg_path)
			rahul = natural.Config("en_IN-rahul-medium", cfg_path)
			af = natural.Config("af_ZA-google-medium", cfg_path)
			self.assertTrue(priya.hissy)
			self.assertEqual(512, priya.hop_length)
			self.assertTrue(rahul.final_stop)
			self.assertTrue(rahul.short_chunks)
			self.assertTrue(rahul.normal_speed_short_input)
			self.assertEqual(7, af.speaker)

	def test_tiny_voca_ids_match_android(self):
		"""Same cases and ids as Android's TinyVocaTest (Russian M, French F, Arabic, Tiny Vanya): own replace map,
		an empty fallback list (not English's), stress on ɨ and on French ø œ y."""
		res = os.path.join(os.path.dirname(os.path.dirname(HERE)), "android", "test", "resources")
		cases = {
			("ru_RU-tiny_voca_m-medium", "tiny_voca_ru_m.onnx.json"): [
				("ʒˈyʑnʲ ɕˈɑstʲjjɪ tʃʲɪtˈyrnʌttsʌtʲ",
					[1, 38, 58 | 1 << 16, 36, 47, 3, 39, 53 | 1 << 16, 33, 22, 52, 52, 56, 3, 43, 56, 21, 58 | 1 << 16, 50, 46, 60, 21, 42, 60, 22, 6, 2])],
			("fr_FR-tiny_voca_f-medium", "tiny_voca_fr_f.onnx.json"): [
				("lə- bˈœf ɛt øʁˈø.", [1, 33, 47, 3, 18, 46 | 1 << 16, 23, 3, 39, 19, 3, 45, 34, 45 | 1 << 16, 6, 2]),
				("yn ʁˈy tʁɛ pø kɔnˈy, ", [1, 44, 30, 3, 34, 44 | 1 << 16, 3, 19, 34, 39, 3, 17, 45, 3, 21, 41, 30, 44 | 1 << 16, 5, 2])],
			("ar_JO-tiny_voca_assistant_f-medium", "tiny_voca_ar_f.onnx.json"): [
				("qˈa.ːf", [1, 24, 48 | 1 << 16, 16, 6, 2]),
				("sˈadː ʔˈiːd", [1, 26, 41 | 1 << 16, 13, 13, 3, 38, 45 | 1 << 16, 13, 6, 2]),
				("nˈut̪quh", [1, 23, 43 | 1 << 16, 29, 24, 43, 17, 6, 2])],
			("ru_RU-tiny_vanya_f-medium", "tiny_vanya_f.onnx.json"): [
				("tˈy prˈɑvda dˈumʌɭ, ʃto ˈja zabˈudu",
					[1, 19, 78 | 1 << 16, 3, 17, 32, 71 | 1 << 16, 24, 20, 70, 3, 20, 83 | 1 << 16, 30, 85, 34, 5, 3, 27, 19, 80, 3, 86 | 1 << 16, 3, 26, 70, 18, 83 | 1 << 16, 20, 83, 6, 2]),
				("jˈɵɭka u prʲitʃʲˈɑɭa, aftʌmʌbʲˈiɭʲ",
					[1, 35, 82 | 1 << 16, 34, 21, 70, 3, 83, 3, 17, 51, 76, 54, 71 | 1 << 16, 34, 70, 5, 3, 70, 23, 19, 85, 30, 85, 41, 76 | 1 << 16, 52, 6, 2]),
				("maˈjak ɪ tsˈɛntr, dʒˈɑs",
					[1, 30, 70, 86 | 1 << 16, 21, 3, 77, 3, 36, 74 | 1 << 16, 31, 19, 32, 5, 3, 38, 71 | 1 << 16, 25, 6, 2])],
			("ja_JP-tiny_voca_f-medium", "tiny_voca_ja_f.onnx.json"): [
				("kˈæɴdʑioʊ jˈoʊmimæsɯᵝ", [1, 21, 65587, 79, 82, 48, 62, 3, 37, 65598, 32, 48, 32, 51, 27, 76, 6, 2]),
				("kʲˈoʊoʊ, ˈikimæsɯᵝkæ?", [1, 83, 65598, 62, 5, 3, 65584, 21, 48, 32, 51, 27, 76, 21, 51, 7, 2])],
			("vi_VN-tiny_voca_f-medium", "tiny_voca_vi_f.onnx.json"): [
				("t̪ˈiɛɜŋ vˈiɛ6t̪, ɗˈɛ6p!", [196609, 786447, 852009, 917531, 196611, 1572878, 1638441, 1703951, 196612, 1572881, 1638432, 1703965, 196615, 196610]),
				("fˈeɪsbʊk", [196609, 262157, 327711, 393261, 393236, 196611, 262155, 327718, 393240, 196613, 196610]),
				("lˈyɔ kˈyɜɔ", [196609, 262163, 327713, 393260, 196611, 786456, 852001, 917548, 196613, 196610]),
				("mˈo6t̪ tʃwˈiɛɜn", [196609, 1572876, 1638439, 1703951, 196611, 786454, 852012, 852009, 917522, 196613, 196610]),
				("mˈyə2jnˈam bˈaː mˈyə7j", [196609, 524300, 589866, 655405, 196611, 262162, 327717, 393228, 196611, 262155, 327716, 196611, 262156, 327722, 393261, 196613, 196610])],
			("it_IT-tiny_voca_f-medium", "tiny_voca_it_f.onnx.json"): [
				("impostatsiˈonɪ dˌella famˈiʎa", [1, 45, 28, 17, 46, 25, 19, 42, 38, 38, 36, 65582, 29, 45, 3, 20, 131115, 32, 32, 42, 3, 23, 42, 28, 65581, 33, 33, 42, 6, 2]),
				("ˌoɲɲɪ messˈadʒːo", [1, 131118, 30, 30, 45, 3, 28, 43, 25, 25, 65578, 41, 41, 46, 6, 2])],
			("ru_RU-emma-medium", "emma_ru.onnx.json"): [
				("tˈy prˈɑvda", [1, 21, 58 | 1 << 16, 3, 17, 50, 53 | 1 << 16, 31, 23, 53, 6, 2])],
			("en_US-emma_f2-medium", "emma_en_f2.onnx.json"): [
				("həlˈoʊ!", [1, 31, 74, 62 | 1 << 16, 8, 2])],
		}
		for (key, name), items in cases.items():
			config = natural.Config(key, os.path.join(res, name))
			if not key.startswith("en_"):
				self.assertEqual({}, config.fallback)
			voice = natural.TinyVocaVoice.__new__(natural.TinyVocaVoice)
			voice.config = config
			voice.keys = sorted((k for k in config.ids if not k.startswith("<") and k not in "_^$"), key=len, reverse=True)
			for ipa, packed in items:
				tokens, stress = voice.ids(ipa)
				self.assertEqual(packed, [t | s << 16 for t, s in zip(tokens, stress)], ipa)
		self.assertEqual("Lưo trữ, nghiên cứo, rượu, LƯo", natural.tiny_tonal_text("Lưu trữ, nghiên cứu, rượu, LƯU"))
		self.assertAlmostEqual(-0.173, natural.Config("ru_RU-tiny_vanya_f-medium", os.path.join(res, "tiny_vanya_f.onnx.json")).pitch_offset, places=6)

	def test_own_readers_ids_match_android(self):
		"""Korean, Chinese and Kazakh from hangulPinyin.c: TinyVocaTest's cases."""
		res = os.path.join(os.path.dirname(os.path.dirname(HERE)), "android", "test", "resources")
		for key, name, reader, sounds, packed in (
			("zh_CN-tiny_voca_f-medium", "tiny_voca_zh_f.onnx.json", "pinyin", "nAiJxAaʊN, xAwFaFɻC.",
				[196609, 17, 589865, 21, 852017, 196612, 21, 327732, 327714, 131105, 196613, 196610]),
			("ko_KR-tiny_voca_m-medium", "tiny_voca_ko_m.onnx.json", "hangul", "tAaBlCkAiB kAaBp̚Cs͈AiB",
				[196609, 12, 65572, 131101, 13, 65569, 196611, 13, 65572, 131102, 24, 65569, 196613, 196610]),
			("kk_KZ-tiny_voca_f-medium", "tiny_voca_kk_f.onnx.json", "kazakh", "sʲAɐAlʲAeBmʲA, kAaAlAaAjAsAɨBɕA?",
				[1, 34, 59, 49, 65591, 45, 5, 25, 53, 48, 53, 52, 33, 65594, 39, 7, 2]),
		):
			config = natural.Config(key, os.path.join(res, name))
			self.assertEqual(reader, config.voice_reader)
			tokens, places = natural.read_ids(sounds, config)
			self.assertEqual(packed, [t | p << 16 for t, p in zip(tokens, places)])

	def test_ja_yomi_encode_and_read_ids(self):
		"""ja_yomi encodes pitch 0..3 as A..D, aliases moraic N to ɴ, and uses none=0."""
		with tempfile.TemporaryDirectory() as d:
			cfg_path = os.path.join(d, "ja.onnx.json")
			with open(cfg_path, "w", encoding="utf-8") as f:
				json.dump({
					"audio": {"sample_rate": 24000, "quality": "medium"},
					"espeak": {"voice": "ja"},
					"phoneme_type": "tiny_voca",
					"language": {"code": "ja_JP", "family": "ja"},
					"phoneme_id_map": {
						"_": [0], "^": [1], "$": [2], "<sp>": [4], ".": [5], ",": [5],
						"k": [10], "o": [11], "N": [12], "ɴ": [12], "n": [13], "i": [14], "ch": [15], "w": [16], "a": [17],
					},
					"tiny_voca": {"reader": "ja_yomi", "stress": False, "files": {
						"reading.onnx": {"path": "community-v7/reading.onnx", "size_bytes": 1, "md5_digest": "0" * 32},
						"accent.onnx": {"path": "community-v7/accent.onnx", "size_bytes": 1, "md5_digest": "0" * 32},
						"yomi.json": {"path": "community-v7/yomi.json", "size_bytes": 1, "md5_digest": "0" * 32},
					}},
				}, f)
			config = natural.Config("ja_JP-tiny_voca_professor-medium", cfg_path)
		self.assertEqual("ja_yomi", config.voice_reader)
		encoded = natural._ja_encode_layer1(
			"こんにちは、",
			["コ", "ン", "ニ", "チ", "ワ"],
			[0, 0, 0, 0, 0],
			[0, 0, 0, 0, 2],
			[False] * 5,
			["", "/", "_"],
		)
		self.assertIn("ɴ", encoded)
		self.assertNotIn("N", encoded)
		self.assertTrue(encoded.endswith("."))
		tokens, pitch = natural.read_ids(encoded, config)
		self.assertEqual(config.ids["^"][0], tokens[0])
		self.assertEqual(0, pitch[0])
		self.assertIn(12, tokens)  # moraic N mapped via lowercase ɴ
		self.assertEqual(5, tokens[-2])  # closing mark
		self.assertEqual(0, pitch[-2])
		self.assertEqual(config.ids["$"][0], tokens[-1])
		self.assertEqual(0, pitch[-1])
		# Phrase break '_' becomes ", " -> close id 5
		broken = natural._ja_encode_layer1(
			"コン。ワ", ["コ", "ン", "ワ"], [0, 1, 0], [0, 2, 0], [False] * 3, ["", "/", "_"],
		)
		self.assertIn(", ", broken)
		btok, bpitch = natural.read_ids(broken, config)
		self.assertIn(5, btok[:-2])
		self.assertEqual(3, bpitch[btok.index(12)])  # odaka fall -> pitch 3
		# Long unpunctuated sentence splits at max_chars without silently dropping text.
		y = natural.JaYomi.__new__(natural.JaYomi)
		y.max_chars = 10
		parts = y._split_long("あいうえお、かきくけこ、さしすせそ")
		self.assertGreaterEqual(len(parts), 2)
		self.assertTrue(all(len(p) <= 10 for p in parts))
		self.assertIn("さしすせそ", "".join(parts))

	def test_hebrew_and_word_stress_read_as_the_app_does(self):
		"""The app's tests read the same two files (HebrewReaderTest, WordStressTest)."""
		android = os.path.join(os.path.dirname(os.path.dirname(HERE)), "android")

		def rows(name):
			with open(os.path.join(android, "test", "resources", name), encoding="utf-8") as f:
				return [line.rstrip("\n").split("\t") for line in f]

		scores = lambda values: types.SimpleNamespace(floats=lambda: values)

		class Model:
			said = {}

			def run(self, feeds):
				return self.said[tuple((feeds.get("input_ids") or feeds.get("ids")))]

		with mock.patch.object(natural.Tensor, "make", lambda nv, kind, values, shape: list(values)), \
				mock.patch.object(natural, "Session", lambda *a: Model()), \
				mock.patch.object(natural, "optimized_copy", lambda model: None):
			hebrew, english, wanted, text = rows("hebrew_reader.txt"), {}, {}, None
			for kind, *f in hebrew:
				if kind == "T":
					wanted[text := f[0]] = []
				elif kind == "E":
					english[f[0]] = natural.FIELD_SEP.join(("S", "0", "1", f[1]))
				elif kind == "O":
					wanted[text].append((int(f[0]), int(f[1]), f[3], f[2] == "1"))
				else:
					ids, consonants, vowels, stress = (x.split(" ") for x in f)
					one = lambda best, width: [float(k == int(b)) for b in best for k in range(width)]
					Model.said[tuple(map(int, ids))] = {
						"consonant_logits": scores(one(consonants, 25)), "vowel_logits": scores(one(vowels, 6)),
						"stress_logits": scores([x for s in stress for x in (0.0, float(s))])}
			words = natural.naturalText.number_words
			data = os.path.join(android, "data")
			with mock.patch.object(natural, "_phonemize", lambda nv, voice, word, tie: english[word]), \
					mock.patch.object(natural.naturalText, "number_words", lambda lang, d=None: words(lang, data)):
				reader = natural.HebrewReader(None, "renikud.onnx")
				for text, want in wanted.items():
					self.assertEqual(want, [tuple(c) for c in reader.clauses(text)], text)

			for said, read in rows("ja_plain.txt"):
				self.assertEqual(read, natural._ja_plain(said), said)

			stress = None
			for kind, *f in (belarusian := rows("word_stress.txt")):
				if kind == "W":
					stress = natural.WordStress(None, "be_stress.onnx", dict(zip(("letters", "vowels", "stressed", "words"), f)))
				elif kind == "R":
					Model.said[tuple(map(int, f[0].split(" ")))] = {"logits": scores([float(x) for x in f[1].split(" ")])}
			for kind, *f in belarusian:
				if kind == "T":
					text = f[0]
				elif kind == "O":
					self.assertEqual(f[3], stress.apply(f[2], text[int(f[0]):int(f[1])]), text)

	def test_paradee_ids_and_config(self):
		self.assertIs(natural.KINDS["paradee"], natural.ParadeeVoice)
		with tempfile.TemporaryDirectory() as d:
			path = os.path.join(d, "paradee.onnx.json")
			with open(path, "w", encoding="utf-8") as f:
				json.dump({
					"audio": {"sample_rate": 24000, "quality": "medium"},
					"espeak": {"voice": "pt-br"},
					"phoneme_type": "paradee",
					"hop_length": 600,
					"language": {"code": "pt_BR", "family": "pt"},
					"phoneme_id_map": {"_": [0], "^": [0], "$": [0], " ": [16], ",": [3],
						"a": [43], "o": [57], "ˈ": [156], "̃": [17]},
				}, f)
			config = natural.Config("pt_BR-paradee_alex-medium", path)
		voice = natural.ParadeeVoice.__new__(natural.ParadeeVoice)
		voice.config = config
		self.assertEqual("paradee", config.kind)
		self.assertEqual(1.25, voice.max_model_speed)
		self.assertEqual([0, 156, 43, 17, 16, 57, 0], voice.ids("ˈã o"))

	def test_tiny_indic_ids_match_android(self):
		"""The RL10x Indic front end gives Android's TinyIndicTest ids for its 275 cases."""
		res = os.path.join(os.path.dirname(os.path.dirname(HERE)), "android", "test", "resources")
		config = natural.Config("hi_IN-tiny_voca_indic-medium", os.path.join(res, "tiny_voca_indic_hi.onnx.json"))
		self.assertIsNotNone(config.indic)
		own = {
			lang: natural.Config(lang + "_IN-tiny_voca_indic-medium", os.path.join(res, f"tiny_voca_indic_{lang}.onnx.json"))
			for lang in ("sd", "mni")
		}
		n = 0
		with open(os.path.join(res, "tiny_indic_cases.tsv"), encoding="utf-8") as f:
			for line in f:
				if line.startswith("#"):
					continue
				lang, ipa, packed = line.rstrip("\n").split("\t")
				c = own.get(lang, config)
				tokens, nasal = natural.tiny_indic_ids(ipa, c.indic, c.ids)
				self.assertEqual([int(x) for x in packed.split()], [t | m << 16 for t, m in zip(tokens, nasal)], lang + " " + ipa)
				n += 1
		self.assertEqual(275, n)

	def test_store_catalog_new_voices_and_extra_files(self):
		with tempfile.TemporaryDirectory() as d:
			store = naturalStore.Store(d)
			self.assertEqual("Assamese", store.language_name("as"))
			self.assertEqual(73, len(store.languages))
			self.assertEqual(414, len(store.voices))
			personal_path = os.path.join(os.path.dirname(os.path.dirname(HERE)), "android", "assets", "piper", "personal_voices.json")
			with open(personal_path, encoding="utf-8") as f:
				personal = json.load(f)
			for key in personal:
				self.assertNotIn(key, store.voices)
			self.assertEqual(["af_ZA-google-medium"], store.languages["af"])
			self.assertEqual(["ku_TR-berfin_renas-medium", "ku_TR-kurmanci-medium"], store.languages["ku"])
			self.assertEqual("ku_TR-berfin_renas-medium", store.recommended("ku"))
			self.assertEqual(["ckb_IQ-vekol-medium"], store.languages["ckb"])
			self.assertEqual(
				[
					"uz_UZ-tiny_voca_lumo_bekzod-medium", "uz_UZ-tiny_voca_bekzod-medium",
					"uz_UZ-tiny_voca_lumo_jasur-medium", "uz_UZ-tiny_voca_lumo_nilufar-medium",
					"uz_UZ-tiny_voca_lumo_madina-medium", "uz_UZ-tiny_voca_nilufar-medium",
					"uz_UZ-cv30fd02-medium",
				],
				store.languages["uz"],
			)
			self.assertEqual("zh_CN-tiny_voca_f-medium", store.recommended("zh"))
			self.assertEqual("ko_KR-tiny_voca_m-medium", store.recommended("ko"))
			self.assertEqual("sw_KE-tiny_voca_f-medium", store.languages["sw"][0])
			self.assertIn("pt_BR-paradee_alex-medium", store.languages["pt"])
			self.assertIn("pt_PT-tiny_voca_m02-medium", store.languages["pt"])
			self.assertIn("ta_IN-paradee_siddhant-medium", store.languages["ta"])
			self.assertIn("tr_TR-tiny_voca_f-medium", store.languages["tr"])
			self.assertEqual("tr_TR-tiny_voca_clarvia_f-medium", store.recommended("tr"))
			self.assertEqual("fr_FR-tiny_voca_light_f-medium", store.recommended("fr"))
			self.assertEqual("el_GR-tiny_voca_m-medium", store.recommended("el"))
			self.assertEqual("ur_PK-tiny_voca_f-medium", store.recommended("ur"))
			self.assertEqual("it_IT-tiny_voca_f-medium", store.recommended("it"))
			self.assertEqual("fa_IR-tiny_ava_mana-medium", store.recommended("fa"))
			self.assertEqual("vi_VN-tiny_voca_m-medium", store.recommended("vi"))
			self.assertEqual("ru_RU-tiny_vanya_f-medium", store.languages["ru"][0])
			self.assertEqual("ar_JO-tiny_voca_assistant_f-medium", store.languages["ar"][0])
			self.assertEqual("ja_JP-tiny_voca_professor-medium", store.languages["ja"][0])
			self.assertEqual("si_LK-tiny_voca_f-medium", store.languages["si"][0])
			self.assertEqual("en_US-tiny_voca_assistant_m-medium", store.recommended("en"))
			self.assertEqual("en_US-kitten_vincent-medium", store.recommended("en", ["tiny_voca", "kale"]))
			self.assertIsNone(store.recommended("ckb", ["piper"]))
			self.assertEqual([], store.offered("ckb", ["piper"]))
			self.assertEqual(store.voice_keys("en"), store.offered("en", []))
			with mock.patch.object(store, "is_installed", lambda key: key == "en_US-kitten_max-medium"):
				listed = store.offered("en", ["kitten", "pocket"])
			self.assertEqual(["en_US-kitten_max-medium"], [k for k in listed if "kitten" in k or "pocket" in k])
			english = store.voice_keys("en")
			with mock.patch.object(store, "is_installed", lambda key: key == english[-1]):
				self.assertEqual(english[:5] + english[-1:], store.short_list(english))
				british = next(k for k in english if k.startswith("en_GB"))
				self.assertEqual({british, *english[:4], english[-1]}, set(store.short_list(english, "GB")))
				self.assertEqual(english[:7], store.short_list(english[:7]))  # two more are not worth a button
				self.assertEqual(english[:5], store.short_list(english[:8]))
				self.assertEqual([], store.short_list([], "GB"))
			kinds = [naturalStore.engine(k, v) for k, v in store.voices.items()]
			self.assertEqual(
				{"letters": 29, "tiny_voca": 123, "kitten": 26, "kokoro": 6, "kale": 10, "paradee": 9, "pocket": 7},
				{e: kinds.count(e) for e in naturalStore.ENGINES if e != "piper"})
			books = [k for k in store.voices if naturalStore.is_for_long_reading(k)]
			self.assertEqual(6, len(books))
			self.assertIn("samples-v1/af_ZA-google-medium.mp3", store.voices["af_ZA-google-medium"]["sample_url"])
			self.assertIn("samples-v1/ku_TR-berfin_renas-medium.mp3", store.voices["ku_TR-berfin_renas-medium"]["sample_url"])
			pocket = next((k for k, v in store.voices.items() if v.get("extra_files") and "pocket" in k), None)
			self.assertIsNotNone(pocket)
			entry = store.voices[pocket]
			files_sum = sum(i["size_bytes"] for i in entry["files"].values())
			extras_sum = sum(i["size_bytes"] for i in entry["extra_files"].values())
			expected = files_sum + extras_sum + naturalStore.ORT_AT[1]
			self.assertEqual(expected, store.download_bytes(pocket))

	def test_fuller_sound_matches_android(self):
		"""nv_voice_tone gives VoiceToneTest's numbers, in one piece or two, and nothing of a chunk stays plain."""
		import ctypes, json
		dll_path = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers", "espeakAdvanced", "x64", "espeak-ng.dll")
		if not os.path.isfile(dll_path):
			self.skipTest("x64 DLL not built yet")
		nv = natural._bind(ctypes.cdll.LoadLibrary(dll_path))
		n = 11025
		buzz = [((i * 7919 % 200) / 100 - 1) * (0.3 if i < 5512 else 0.06) for i in range(n)]
		tone, state = (ctypes.c_float * 6)(4, 1.5, -2, 3, -4, -1), ctypes.c_double * 13
		whole, pieces = (ctypes.c_float * n)(*buzz), (ctypes.c_float * n)(*buzz)
		nv.nv_voice_tone(whole, n, 22050, tone, 0.15, state())
		for at, expected in ((100, 0.076068), (3000, -0.302187), (5000, -0.299869), (8000, -0.074135), (11000, -0.084467)):
			self.assertAlmostEqual(expected, whole[at], places=4)
		carried = state()
		for start, count in ((0, 3200), (3200, n - 3200)):
			nv.nv_voice_tone(ctypes.byref(pieces, 4 * start), count, 22050, tone, 0.15, carried)
		self.assertEqual(list(whole), list(pieces))
		with open(os.path.join(os.path.dirname(HERE), "..", "android", "assets", "piper", "voice_tone.json"), encoding="utf-8") as f:
			tones = json.load(f)
		with open(naturalStore.CATALOG, encoding="utf-8") as f:
			voices = json.load(f)["voices"]
		self.assertEqual({k: tones.get(k) for k in voices}, {k: v.get("tone") for k, v in voices.items()})

	def test_dll_treble_cut_and_better_pronunciation(self):
		import ctypes, math
		dll_path = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers", "espeakAdvanced", "x64", "espeak-ng.dll")
		if not os.path.isfile(dll_path):
			self.skipTest("x64 DLL not built yet")
		dll = ctypes.cdll.LoadLibrary(dll_path)
		nv = natural._bind(dll)
		# Low frequency (~250 Hz at 22050 Hz) barely changes; high frequency (~8 kHz) attenuates by ~8 dB (~0.4x)
		n = 2048
		low = (ctypes.c_float * n)(*(math.sin(2 * math.pi * 250 * i / 22050) for i in range(n)))
		high = (ctypes.c_float * n)(*(math.sin(2 * math.pi * 8000 * i / 22050) for i in range(n)))
		in_pieces = (ctypes.c_float * n).from_buffer_copy(high)
		state = ctypes.c_double * 4
		nv.nv_treble_cut(low, n, 22050, state())
		nv.nv_treble_cut(high, n, 22050, state())
		# The pieces of one chunk come out as the whole would: no click where they join.
		carried = state()
		for start, count in ((0, 700), (700, n - 700)):
			nv.nv_treble_cut(ctypes.byref(in_pieces, 4 * start), count, 22050, carried)
		self.assertEqual(list(high), list(in_pieces))
		# The limiter keeps what is below its knee, and bends the rest below full scale.
		samples = (ctypes.c_float * 4)(0.1, 0.5, -0.5, 0.05)
		nv.nv_limit(samples, 4, 4.0)
		self.assertAlmostEqual(0.1, samples[0], places=6)
		self.assertTrue(0.7 < samples[1] * 4.0 < 1.0)
		self.assertEqual(samples[1], -samples[2])
		rms_low = (sum(low[i] ** 2 for i in range(512, n)) / (n - 512)) ** 0.5
		rms_high = (sum(high[i] ** 2 for i in range(512, n)) / (n - 512)) ** 0.5
		self.assertGreater(rms_low, 0.65)
		self.assertLess(rms_high, 0.45)

		data = os.fsencode(os.path.join(os.path.dirname(HERE), "addon", "synthDrivers"))
		rate = dll.espeak_Initialize(2, 0, data, 0x8000)
		self.assertGreater(rate, 0)
		dll.espeak_SetVoiceByName(b"nl")
		dll.espeak_TextToPhonemes.restype = ctypes.c_char_p
		def phon(word):
			buf = ctypes.c_char_p(word.encode("utf-8"))
			ptr = ctypes.byref(buf)
			return dll.espeak_TextToPhonemes(ptr, 1, 2)
		dll.espeak_SetParameter(8, 0, 0)
		off_p = phon("irritant")
		dll.espeak_SetParameter(8, 2, 0)
		on_p = phon("irritant")
		dll.espeak_SetParameter(8, 0, 0)
		self.assertNotEqual(off_p, on_p)

	def test_cancelled_download_cleans_part_and_folder(self):
		with tempfile.TemporaryDirectory() as d:
			store = naturalStore.Store(d)
			key = next(iter(store.voices))
			open(store.runtime, "wb").close()
			cancel = threading.Event()
			cancel.set()

			class FakeResp:
				def __enter__(self):
					return self

				def __exit__(self, *args):
					return False

				def read(self, _n):
					return b"data"

			with mock.patch.object(naturalStore, "_open", return_value=FakeResp()):
				with self.assertRaises(naturalStore.Cancelled):
					store.install(key, cancel=cancel)
			self.assertFalse(os.path.exists(store.voice_dir(key)))
			if os.path.isdir(store.shared_dir):
				parts = [n for n in os.listdir(store.shared_dir) if n.endswith(".part")]
				self.assertEqual([], parts)


class DownloadSpeedTests(unittest.TestCase):
	def test_lookup_does_not_wait_for_a_missing_ipv6_answer(self):
		"""Some DNS servers take ~12 s to say a host has no IPv6 address (github.com):
		the IPv4 answer is used as soon as it comes."""
		import socket
		import time

		def slow_getaddrinfo(host, port, family=0, kind=0, *args):
			if family == socket.AF_INET6:
				time.sleep(3)
				raise socket.gaierror("no IPv6")
			return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("192.0.2.1", port))]

		naturalStore._dns_cache.clear()
		with mock.patch.object(naturalStore.socket, "getaddrinfo", side_effect=slow_getaddrinfo):
			start = time.monotonic()
			found = naturalStore._resolve("example.invalid", 443)
			took = time.monotonic() - start
		naturalStore._dns_cache.clear()
		self.assertLess(took, 1.0)
		self.assertEqual([("192.0.2.1", 443)], [a[4] for a in found])

	def test_range_fetch_reassembles_parts_in_order(self):
		blob = bytes(range(256)) * 1000

		class Part:
			def __init__(self, data):
				self.data, self.at = data, 0

			def __enter__(self):
				return self

			def __exit__(self, *args):
				return False

			def read(self, n):
				out = self.data[self.at: self.at + n]
				self.at += len(out)
				return out

		def fake_open(url, start=None, end=None):
			return Part(blob[start: end + 1])

		seen = []
		with mock.patch.object(naturalStore, "_open", side_effect=fake_open):
			got = naturalStore._fetch_range("u", 1000, 200000, lambda d, t: seen.append((d, t)), parts=4)
		self.assertEqual(blob[1000:201000], bytes(got))
		self.assertEqual((200000, 200000), seen[-1])


class PhraseCacheTests(unittest.TestCase):
	class FakeTensor:
		def __init__(self, samples, lead=0):
			self.buf = (natural.c_float * len(samples))(*samples)
			self.lead_samples = lead

		def info(self):
			return [len(self.buf)], natural.FLOAT, natural.ctypes.addressof(self.buf), len(self.buf)

	def test_replays_a_copy_with_its_lead_in(self):
		cache = natural.PhraseCache()
		key = ("v", 0, 1.0, (1.0, 1.0), "həloʊ")
		self.assertIsNone(cache.get(key))
		cache.put(key, self.FakeTensor([0.1, 0.2, 0.3], lead=1), 22050)
		first = cache.get(key)
		self.assertEqual(1, first.lead_samples)
		_shape, _type, ptr, count = first.info()
		self.assertEqual(3, count)
		first.buf[0] = 9.0  # the treble cut changes audio in place
		self.assertAlmostEqual(0.1, cache.get(key).buf[0], places=4)
		self.assertEqual((2, 1), (cache.hits, cache.misses))

	def test_long_chunks_are_not_kept_and_old_ones_go_first(self):
		cache = natural.PhraseCache()
		cache.put(("v", 0, 1.0, (1, 1), "long"), self.FakeTensor([0.0] * 400), 100)  # 4 s at 100 Hz
		self.assertIsNone(cache.get(("v", 0, 1.0, (1, 1), "long")))
		cache.MAX_BYTES = 2 * 250
		for i in range(3):
			cache.put(("v", 0, 1.0, (1, 1), str(i)), self.FakeTensor([0.0] * 100), 100)
		self.assertIsNone(cache.get(("v", 0, 1.0, (1, 1), "0")))
		self.assertIsNotNone(cache.get(("v", 0, 1.0, (1, 1), "2")))
		cache.put(("w", 0, 1.0, (1, 1), "x"), self.FakeTensor([0.0] * 10), 100)
		cache.forget("v")
		self.assertEqual([("w", 0, 1.0, (1, 1), "x")], list(cache.entries))
		self.assertEqual(20, cache.size)

	def test_speaker_names_and_default(self):
		with tempfile.TemporaryDirectory() as d:
			path = os.path.join(d, "c.json")
			with open(path, "w", encoding="utf-8") as f:
				json.dump({"num_speakers": 3, "default_speaker_id": 2,
					"speaker_id_map": {"anna": 0, "ben": 1, "cleo": 2}, "phoneme_id_map": {}}, f)
			config = natural.Config("xx_XX-test-medium", path)
		self.assertEqual(2, config.default_speaker)
		self.assertEqual({0: "anna", 1: "ben", 2: "cleo"}, config.speaker_names)


class DriverPlanAndPanelTests(unittest.TestCase):
	def _load_package_modules(self, with_panel=False):
		import importlib.util
		import types
		import builtins
		addon_pkg = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers", "espeakAdvanced")
		builtins.__dict__.setdefault("_", lambda s: s)

		class BaseProsody:
			settingName = ""

			def __init__(self, offset=0, multiplier=1):
				self._offset = offset
				self._multiplier = multiplier

			@property
			def multiplier(self):
				if self._offset:
					return (50 + self._offset) / 50
				return self._multiplier

		class PitchCommand(BaseProsody):
			settingName = "pitch"

		class RateCommand(BaseProsody):
			settingName = "rate"

		class VolumeCommand(BaseProsody):
			settingName = "volume"

		class BreakCommand:
			def __init__(self, time=0):
				self.time = time

		class CharacterModeCommand:
			def __init__(self, state=False):
				self.state = state

		class IndexCommand:
			def __init__(self, index=0):
				self.index = index

		class EndUtteranceCommand:
			pass

		class LangChangeCommand:
			def __init__(self, lang=None):
				self.lang = lang

		commands = types.ModuleType("speech.commands")
		commands.BreakCommand = BreakCommand
		commands.CharacterModeCommand = CharacterModeCommand
		commands.EndUtteranceCommand = EndUtteranceCommand
		commands.IndexCommand = IndexCommand
		commands.SynthParamCommand = (BaseProsody, CharacterModeCommand, LangChangeCommand)
		commands.LangChangeCommand = LangChangeCommand
		commands.PitchCommand = PitchCommand
		commands.RateCommand = RateCommand
		commands.VolumeCommand = VolumeCommand
		speech_mod = types.ModuleType("speech")
		speech_mod.commands = commands

		addonHandler = types.ModuleType("addonHandler")
		addonHandler.initTranslation = lambda: None
		logHandler = types.ModuleType("logHandler")
		logHandler.log = types.SimpleNamespace(debugWarning=lambda *a, **k: None, error=lambda *a, **k: None, warning=lambda *a, **k: None, info=lambda *a, **k: None)
		driverSetting = types.ModuleType("autoSettingsUtils.driverSetting")
		driverSetting.BooleanDriverSetting = lambda *a, **k: object()
		driverSetting.DriverSetting = lambda *a, **k: object()
		driverSetting.NumericDriverSetting = lambda *a, **k: object()
		autoSettings = types.ModuleType("autoSettingsUtils")
		autoSettings.driverSetting = driverSetting
		synthHandler = types.ModuleType("synthDriverHandler")
		synthHandler.StringParameterInfo = lambda id, name: types.SimpleNamespace(id=id, displayName=name)

		class DictLoader:
			def __init__(self, attrs):
				self.attrs = attrs

			def create_module(self, spec):
				return None

			def exec_module(self, mod):
				mod.__dict__.update(self.attrs)

		nvda_engine = types.ModuleType("synthDrivers._espeak")
		nvda_engine.__spec__ = importlib.util.spec_from_loader(
			"synthDrivers._espeak",
			DictLoader({
				"espeakRATE": 1, "espeakOPTIONS": 8, "isSpeaking": False,
				"getParameter": lambda p, c=1: 175, "setParameter": lambda p, v, r=0: None,
				"speak": lambda s: None, "_execWhenDone": lambda f, *a, **k: f(*a, **k),
			}),
			origin="<fake_engine>",
		)

		def _fake_driver_exec(mod):
			mod._espeak = None

			class FakeNvdaDriver:
				supportedSettings = ()
				pitch = 50
				volume = 100
				def __init__(self): pass
				def cancel(self): pass
				def terminate(self): pass
				def _onIndexReached(self, i): pass
				def speak(self, seq):
					out = []
					for it in seq:
						if isinstance(it, PitchCommand) and it.multiplier != 1:
							out.append(f'<prosody pitch="{int(round(it.multiplier * 100))}%">')
						elif isinstance(it, RateCommand) and it.multiplier != 1:
							out.append(f'<prosody rate="{int(round(it.multiplier * 100))}%">')
						elif isinstance(it, CharacterModeCommand):
							out.append(f'<char state="{int(bool(it.state))}">')
						elif isinstance(it, str):
							out.append(it)
					mod._espeak.speak("".join(out))

			mod.SynthDriver = FakeNvdaDriver

		nvda_driver = types.ModuleType("synthDrivers.espeak")
		nvda_driver.__spec__ = importlib.util.spec_from_loader(
			"synthDrivers.espeak",
			type("L", (), {"create_module": lambda s, sp: None, "exec_module": lambda s, m: _fake_driver_exec(m)})(),
			origin="<fake_driver>",
		)
		synthDrivers = types.ModuleType("synthDrivers")
		synthDrivers._espeak = nvda_engine
		synthDrivers.espeak = nvda_driver

		wx_mod = types.ModuleType("wx")
		wx_mod.Panel = object
		wx_mod.Dialog = object
		gui_mod = types.ModuleType("gui")
		gui_mod.guiHelper = types.SimpleNamespace()
		gui_mod.nvdaControls = types.SimpleNamespace(CustomCheckListBox=object)
		gui_mod.settingsDialogs = types.SimpleNamespace(SettingsPanel=object, NVDASettingsDialog=object)
		ui_mod = types.ModuleType("ui")
		lang_mod = types.ModuleType("languageHandler")

		fake_mods = {
			"addonHandler": addonHandler,
			"logHandler": logHandler,
			"speech": speech_mod,
			"speech.commands": commands,
			"autoSettingsUtils": autoSettings,
			"autoSettingsUtils.driverSetting": driverSetting,
			"synthDriverHandler": synthHandler,
			"synthDrivers": synthDrivers,
			"synthDrivers._espeak": nvda_engine,
			"synthDrivers.espeak": nvda_driver,
			"wx": wx_mod,
			"gui": gui_mod,
			"gui.guiHelper": gui_mod.guiHelper,
			"gui.nvdaControls": gui_mod.nvdaControls,
			"gui.settingsDialogs": gui_mod.settingsDialogs,
			"ui": ui_mod,
			"languageHandler": lang_mod,
		}
		np_mod = None
		with mock.patch.dict(sys.modules, fake_mods):
			spec = importlib.util.spec_from_file_location(
				"espeakAdvanced_test", os.path.join(addon_pkg, "__init__.py"),
				submodule_search_locations=[addon_pkg],
			)
			mod = importlib.util.module_from_spec(spec)
			sys.modules["espeakAdvanced_test"] = mod
			try:
				spec.loader.exec_module(mod)
				if with_panel:
					np_spec = importlib.util.spec_from_file_location(
						"espeakAdvanced_test.naturalPanel", os.path.join(addon_pkg, "naturalPanel.py"),
					)
					np_mod = importlib.util.module_from_spec(np_spec)
					sys.modules["espeakAdvanced_test.naturalPanel"] = np_mod
					np_spec.loader.exec_module(np_mod)
			finally:
				sys.modules.pop("espeakAdvanced_test.naturalPanel", None)
				sys.modules.pop("espeakAdvanced_test", None)
		return mod, commands, np_mod

	def test_what_nvda_says_next_is_known_until_it_is_handed_over(self):
		from collections import deque
		mod, cmds, _ = self._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		drv._naturalModule, drv._generation, drv._language = natural, 1, "en"
		drv._voiceFor = lambda lang: "voice"
		drv._readsLetters = lambda key: False
		drv._naturalVoices, drv._assigned, drv._queued = True, {"en": "voice"}, deque()
		drv._voiceSpeed, drv._speaker, drv._style, drv._naturalSpeed = {}, {}, "natural", 100
		mod._engine.bgQueue = types.SimpleNamespace(unfinished_tasks=0)
		drv._onSpeechQueued(["Nothing speaks"])
		self.assertEqual(0, len(drv._queued))
		mod._engine.bgQueue.unfinished_tasks = 1
		drv._onSpeechQueued(["One", cmds.EndUtteranceCommand(), object(), "Two"])
		drv._onSpeechQueued([cmds.IndexCommand(1)])
		drv._onSpeechQueued([cmds.RateCommand(multiplier=2), "Three"])
		self.assertEqual([["One"], ["Two"], ["Three"]], [words for words, _first in drv._queued])

		playing = ["voice", [("text", "a", "", (1.0, 1.0, 1.0)), ("index", 1), ("text", "b", "", (1.0, 1.0, 1.0))]]
		self.assertEqual("b", drv._upcoming([playing], 0, 0)[1])  # first the rest of this utterance
		key, text, speed, _style, _speaker, more = drv._upcoming([playing], 0, 2)
		self.assertEqual(("voice", "One", 1.0, False), (key, text, speed, more))
		drv._handedOver([cmds.IndexCommand(5), "Two"])  # One was dropped by NVDA
		key, text, speed, *_rest = drv._upcoming([playing], 0, 2)
		self.assertEqual(("Three", 2.0), (text, speed))
		drv.cancel()
		self.assertIsNone(drv._upcoming([playing], 0, 2))
		drv._onSpeechQueued(["Four and five"])
		drv._handedOver(["Four"])  # NVDA cut it in two: it would never come as it was noted
		self.assertEqual(0, len(drv._queued))

	def test_plan_preserves_prosody_across_natural_and_espeak(self):
		import types
		mod, cmds, _ = self._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		drv._naturalModule = natural
		drv._generation = 1
		drv._language = "en"
		drv._switchLanguages = True
		drv._voiceFor = lambda fam: "en_US-emma_f2-medium" if fam == "en" else None
		drv._readsLetters = lambda k: False
		drv._voiceSpeed = {}
		drv._style = "natural"
		drv._speaker = {}
		drv._failed = {}
		drv.pitch = 50
		drv.volume = 100
		drv._player = types.SimpleNamespace(samplesPerSec=22050, play=lambda *a, **k: None, real=types.SimpleNamespace(samplesPerSec=22050, feed=lambda *a, **k: None), hold=False)
		calls = []
		drv._natural = types.SimpleNamespace(speak=lambda key, val, outRate, spd, pit, vol, *a, **k: calls.append((key, val, spd, pit, vol)))
		drv._onIndex = lambda i: None

		plan = drv._plan([
			cmds.PitchCommand(offset=30),
			cmds.RateCommand(multiplier=1.25),
			"Hello",
			"A",
			cmds.PitchCommand(),
			cmds.RateCommand(),
			" world",
		])
		self.assertEqual(3, len(plan.parts))
		self.assertEqual((1.6, 1.25, 1.0), plan.parts[0][1][0][3])
		self.assertIn('<prosody pitch="160%">', plan.parts[1])
		self.assertEqual((1.0, 1.0, 1.0), plan.parts[2][1][0][3])

		mod._engine.getParameter = lambda p, c=1: 175
		drv._speakNatural("en_US-emma_f2-medium", plan.parts[0][1] + plan.parts[2][1], lambda: False)
		self.assertEqual(2, len(calls))
		self.assertAlmostEqual(1.25, calls[0][2], places=4)
		self.assertAlmostEqual(1.6, calls[0][3], places=4)
		self.assertAlmostEqual(1.0, calls[1][2], places=4)
		self.assertAlmostEqual(1.0, calls[1][3], places=4)

	def test_total_installed_bytes_dedups_and_includes_extras(self):
		fake_store = type("Store", (), {
			"voices": {
				"v1": {
					"files": {"m.onnx": {"md5_digest": "aaa", "size_bytes": 1000}},
					"extra_files": {"dec.onnx": {"md5_digest": "bbb", "size_bytes": 500}},
				},
				"v2": {
					"files": {"m.onnx": {"md5_digest": "aaa", "size_bytes": 1000}},
					"extra_files": {"tok.json": {"md5_digest": "ccc", "size_bytes": 200}},
				},
			}
		})()
		_, _, np_mod = self._load_package_modules(with_panel=True)
		self.assertEqual(1700, np_mod._totalInstalledBytes(fake_store, ["v1", "v2"]))

	def test_import_is_answered_when_settings_were_closed(self):
		import threading
		import types
		_, _, np_mod = self._load_package_modules(with_panel=True)
		said, updated = [], []
		np_mod.ui.message = said.append
		np_mod.wx.CallAfter = lambda fn, *a: fn(*a)

		def refuse(error):
			def import_voice(paths, language=None):
				raise error
			return import_voice

		class Closed:  # a panel whose window is gone
			_importing = False
			updates = 0

			def _update(self):
				self.updates += 1
				if self.updates > 1:
					raise RuntimeError("wrapped C/C++ object has been deleted")

		for error in (np_mod.naturalImport.LanguageNeeded(), ValueError("damaged")):
			for reopened in (None, types.SimpleNamespace(_update=lambda: updated.append(1))):
				if reopened is not None and not isinstance(error, np_mod.naturalImport.LanguageNeeded):
					np_mod._panel = reopened
				else:
					np_mod._panel = None
				np_mod._driver = types.SimpleNamespace(_store=types.SimpleNamespace(
					import_voices=refuse(error), import_languages=lambda: {"fr": "French"}))
				del said[:]
				np_mod.NaturalVoicesPanel._importVoice(Closed(), ["model.onnx"])
				for t in threading.enumerate():
					if t.name == "espeakAdvanced.import":
						t.join(5)
				self.assertEqual(1, len(said), repr(error))
		self.assertEqual([1], updated)
		self.assertEqual("MMS", np_mod._voiceName("hi-mms-imported"))
		for name, key in (
			("Tiny Voca Woman", "fr_FR-tiny_voca_f-medium"), ("Tiny Voca Man 2", "pt_PT-tiny_voca_m02-medium"),
			("Rasa Woman", "ta_IN-rasa_female-medium"), ("KSS", "ko_KR-kss-medium"), ("Amy", "en_US-amy-medium"),
		):
			self.assertEqual(name, np_mod._voiceName(key))
		# One list of name words: the app's.
		with open(os.path.join(os.path.dirname(os.path.dirname(HERE)), "android", "src", "com", "animeshahilya",
				"espeakng", "piper", "PiperVoiceConfig.java"), encoding="utf-8") as f:
			java = f.read()
		block = java[java.index("NAME_WORDS = "):java.index("SPEAKER_WORD = ")]
		words = {k: v.encode().decode("unicode_escape") if "\\" in v else v
			for k, v in re.findall(r'put\("(\w+)", "([^"]+)"\)', block)}
		words.update({w.lower(): w for w in re.findall(r'"([A-Z0-9]+)"', block)})
		self.assertEqual(words, np_mod._NAME_WORDS)

	def test_a_setting_never_cancels_speech(self):
		"""NVDA would wait for the end of what was cut off, silent until the next key (2026-12-28)."""
		import types
		mod, _cmds, _ = self._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		later, unloaded = [], []
		mod._engine.setParameter = lambda p, v, r=0: None
		mod._engine._execWhenDone = lambda f, *a, **k: later.append(f)
		drv.cancel = lambda: self.fail("speech was cancelled")
		drv._saveNaturalSettings = drv.preload = lambda: None
		drv._natural = types.SimpleNamespace(unload=lambda terminating: unloaded.append(1), revive=lambda: None)
		for change in (drv._set_betterPronunciation, drv._set_smoothHarmonics, drv._set_naturalVoices):
			change(True)
			change(False)
		drv.setNaturalOption("scriptLanguages", "mr", "hi")
		self.assertEqual(2, len(later))  # with the engine's own queue, after what is speaking
		later[0]()
		self.assertEqual([1], unloaded)
		drv._set_naturalVoices(True)
		later[0]()  # on again before it ran
		self.assertEqual([1], unloaded)

	def test_without_a_sound_device_speech_still_ends(self):
		mod, _cmds, _ = self._load_package_modules()

		class NoDevice:
			samplesPerSec = 22050

			def fail(self, *args, **kwargs):
				raise OSError("no device")

			feed = idle = stop = pause = close = fail

		player = mod._Player(NoDevice())
		player.feed(b"\0\0")
		reached = []
		player.play(b"", onDone=lambda: reached.append(1))
		player.play(b"", onDone=lambda: reached.append(2))
		self.assertEqual([], reached)
		player.idle()
		self.assertEqual([1, 2], reached)  # NVDA waits for each index
		player.play(b"", onDone=lambda: reached.append(3))
		player.stop()
		player.idle()
		self.assertEqual([1, 2], reached)
		player.pause(True)
		player.close()

	def test_a_new_sound_device_gets_a_new_player_after_the_old_one_is_gone(self):
		mod, _cmds, _ = self._load_package_modules()
		events, fail = [], []

		class WavePlayer:
			def __init__(self, channels, samplesPerSec, bitsPerSample, outputDevice=""):
				if fail:
					raise OSError("no device")
				self.samplesPerSec = samplesPerSec
				events.append("open")
				self.room = threading.Event()

			def feed(self, data, size=None, onDone=None):
				events.append(data)
				if data == b"long":
					self.room.wait(5)

			def stop(self):
				self.room.set()

			idle = close = stop

			def __del__(self):
				if hasattr(self, "room"):
					events.append("closed")

		class Dll:
			changes, changed = 0, threading.Condition()

			def nv_watch_output(self, _device):
				return 0

			def nv_output_changes(self):
				return self.changes

			def nv_wait_output_change(self, seen):
				with self.changed:
					self.changed.wait_for(lambda: self.changes != seen)
					return self.changes

			def nv_output_changed(self):
				with self.changed:
					self.changes += 1
					self.changed.notify_all()

		def until(condition):
			end = time.monotonic() + 5
			while not condition() and time.monotonic() < end:
				time.sleep(0.005)
			self.assertTrue(condition(), events)

		dll = Dll()
		config = types.SimpleNamespace(conf={"audio": {"outputDevice": "default"}})
		nvwave = types.SimpleNamespace(WavePlayer=WavePlayer)
		with mock.patch.dict(sys.modules, {
				"config": config, "nvwave": nvwave, "NVDAHelper": types.SimpleNamespace(localLib=None)}):
			player = mod._Player(WavePlayer(1, 22050, 16), dll)
			reached = []
			player.play(b"a", onDone=lambda: reached.append(1))
			speech = threading.Thread(target=player.play, args=(b"long",))
			speech.start()
			until(lambda: b"long" in events)
			dll.nv_output_changed()  # while it waits for room
			speech.join(5)
			until(lambda: "closed" in events)
			until(lambda: reached == [1])  # its audio went with the old device
			player.play(b"b", onDone=lambda: reached.append(2))
			self.assertEqual(["open", b"a", b"long", "closed", "open", b"b"], events)
			self.assertEqual([1], reached)
			fail.append(True)  # unplugged, and nothing else there
			dll.nv_output_changed()
			player.play(b"c", onDone=lambda: reached.append(3))
			player.stop()
			player.pause(True)
			player.idle()
			self.assertEqual([1, 2], reached)  # stopped: 3 is not wanted any more
			self.assertEqual("closed", events[-1])
			self.assertEqual(22050, player.samplesPerSec)
			fail.clear()
			dll.nv_output_changed()
			player.play(b"d")
			self.assertEqual(["closed", "open", b"d"], events[-3:])
			player.close()

	def test_an_index_heard_in_time_is_reported_once(self):
		mod, _cmds, _ = self._load_package_modules()
		heard = []
		player = mod._Player(types.SimpleNamespace(
			samplesPerSec=22050, idle=lambda: None, feed=lambda data, size=None, onDone=None: heard.append(onDone)))
		reached = []
		player.play(b"", onDone=lambda: reached.append(1))
		heard[0]()
		player.idle()
		self.assertEqual([1], reached)

	def test_settings_that_cannot_be_saved_still_apply(self):
		mod, _cmds, _ = self._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		with tempfile.TemporaryDirectory() as folder:
			drv._store = types.SimpleNamespace(root=folder)
			os.mkdir(os.path.join(folder, "settings.json"))  # so it cannot be replaced
			drv._writeNaturalSettings({"enabled": True})
			os.rmdir(os.path.join(folder, "settings.json"))
			drv._writeNaturalSettings({"enabled": True})
			with open(os.path.join(folder, "settings.json")) as f:
				self.assertEqual({"enabled": True}, json.load(f))

	def test_deleting_voices_loads_no_others(self):
		mod, _cmds, _ = self._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		drv._assigned = {"en": "a", "fr": "b", "de": "c"}
		drv._saveNaturalSettings = lambda: None
		drv.preload = lambda: self.fail("a voice was loaded")
		drv.unassign(["en", "de", "xx"])
		self.assertEqual({"fr": "b"}, drv.assigned())

	def test_failures_are_said_in_plain_words(self):
		import errno, http.client, urllib.error
		_, _, np_mod = self._load_package_modules(with_panel=True)
		said = lambda e: np_mod._reason(e, "otherwise")
		internet = np_mod._checkInternet()
		for e in (urllib.error.URLError(OSError(11001, "getaddrinfo failed")), TimeoutError("DNS lookup timed out"),
				urllib.error.HTTPError("https://x", 404, "Not Found", {}, None), ConnectionResetError(), http.client.IncompleteRead(b"")):
			self.assertEqual(internet, said(e), repr(e))
		self.assertIn("space", said(OSError(errno.ENOSPC, "No space left on device")))
		self.assertIn("Windows", said(PermissionError(13, "Permission denied")))
		wrapped = IOError("the runtime is damaged")
		wrapped.__cause__ = PermissionError(13, "Permission denied")
		self.assertIn("Windows", said(wrapped))
		for e in (ValueError("truncated header"), IOError("checksum differs"), FileNotFoundError(2, "x")):
			self.assertEqual("otherwise", said(e))
		# Every reason an import gives has its words, with every name filled in.
		folder = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers", "espeakAdvanced")
		source = ""
		for name in ("naturalImport.py", "naturalStore.py"):
			with open(os.path.join(folder, name), encoding="utf-8") as f:
				source += f.read()
		self.assertLessEqual(set(re.findall(r'Problem\("(\w+)"', source)), set(np_mod._IMPORT_PROBLEMS))
		self.assertEqual([], [code for code in np_mod._IMPORT_PROBLEMS if f'"{code}"' not in source])
		for code in np_mod._IMPORT_PROBLEMS:
			self.assertNotIn("{", said(np_mod.naturalImport.Problem(code, file="a.onnx", kind="Matcha", model="b6369a24")))

	def test_import_says_what_is_missing(self):
		import naturalImport
		with tempfile.TemporaryDirectory() as td, tempfile.TemporaryDirectory() as root:
			store = naturalStore.Store(root)

			def code(*files):
				paths = []
				for name, text in files:
					paths.append(os.path.join(td, name))
					with open(paths[-1], "w", encoding="utf-8") as f:
						f.write(text)
				with self.assertRaises(naturalImport.Problem) as raised:
					store.import_voice(paths)
				return raised.exception.code

			config = json.dumps({"phoneme_id_map": {"_": [0]}, "phoneme_type": "espeak"})
			self.assertEqual("no_model", code(("notes.txt", "hello")))
			self.assertEqual("no_model", code(("vocab.json", "{}")))
			self.assertEqual("only_config", code(("a.onnx.json", config)))
			self.assertEqual("several", code(("a.onnx", "a"), ("b.onnx", "b"), ("c.json", config), ("d.json", config)))
			self.assertEqual("unsupported", code(("a.onnx", "a"), ("a.onnx.json", config.replace("espeak", "other"))))

	def test_names_of_languages_countries_and_speakers(self):
		import types
		_, _, np_mod = self._load_package_modules(with_panel=True)
		names = {"ar": "\u00c1rabe", "cs": "Checo", "zh": "chino", "af": "afrik\u00e1ans", "uk": "Ucraniano"}
		self.assertEqual(["af", "ar", "cs", "zh", "uk"], np_mod._byName(names, names.get))
		with open(naturalStore.CATALOG, encoding="utf-8") as f:
			catalog = json.load(f)
		np_mod._driver = types.SimpleNamespace(_store=types.SimpleNamespace(voices=catalog["voices"]))
		told = {code: {k.split("-")[0] for k in np_mod._countries(keys)} for code, keys in catalog["languages"].items()}
		self.assertEqual({"de_CH"}, told["de"])
		self.assertEqual({"en_GB", "en_IN"}, told["en"])
		self.assertEqual({"nl_BE"}, told["nl"])
		self.assertEqual(set(), told["hi"] | told["ja"])
		self.assertTrue(all(np_mod._countries(catalog["languages"]["de"]).values()))
		for name, said in (("M", "Man"), ("f", "Woman"), ("p239", "P239"), ("3", None), ("a" * 128, None), (None, None), ("anna_maria", "Anna Maria")):
			self.assertEqual(said, np_mod._speakerName(name, 3))

	def test_voice_target_speed_and_engine_sonic_ratio(self):
		res = os.path.join(os.path.dirname(os.path.dirname(HERE)), "android", "test", "resources")
		tv = natural.TinyVocaVoice.__new__(natural.TinyVocaVoice)
		tv.config = natural.Config("ru_RU-tiny_vanya_f-medium", os.path.join(res, "tiny_vanya_f.onnx.json"))
		self.assertAlmostEqual(0.876, tv.target_speed(1.0), places=6)
		self.assertAlmostEqual(0.876, tv.clamp_model_speed(tv.target_speed(1.0)), places=6)
		self.assertAlmostEqual(0.876, tv.model_speed(1.0), places=6)
		self.assertAlmostEqual(1.6 * 0.796, tv.target_speed(1.6), places=6)
		self.assertAlmostEqual(1.25, tv.model_speed(1.6), places=6)

		kv = natural.KittenVoice.__new__(natural.KittenVoice)
		kv.config = type("Cfg", (), {"sample_rate": 24000, "normal_speed_short_input": False})()
		self.assertAlmostEqual(1.0, kv.target_speed(1.0), places=6)
		self.assertAlmostEqual(natural.slow_above_normal(1.5), kv.target_speed(1.5), places=6)
		self.assertAlmostEqual(1.25, kv.model_speed(1.5), places=6)

		pv = natural.PocketVoice.__new__(natural.PocketVoice)
		self.assertAlmostEqual(0.6, pv.target_speed(0.6), places=6)
		self.assertAlmostEqual(1.0, pv.model_speed(0.6), places=6)

		sonic_calls = []
		fake_nv = type("FakeNv", (), {
			"nv_sonic_open": staticmethod(lambda rate, speed, pitch, ratio, vol: sonic_calls.append((rate, speed, pitch, ratio, vol)) or 1),
			"nv_sonic_close": staticmethod(lambda handle: None),
		})()
		eng = make_engine(fake_nv)
		tv.nv = fake_nv
		tv.chunks = lambda text: []
		kv.nv = fake_nv
		kv.chunks = lambda text: []

		eng._speak(tv, "hello", 22050, 1.0, 1.0, 1.0, lambda b: None, lambda: False)
		eng._speak(kv, "hello", 22050, 1.5, 1.0, 1.0, lambda b: None, lambda: False)
		self.assertAlmostEqual(1.0, sonic_calls[0][1], places=6)
		self.assertAlmostEqual(natural.slow_above_normal(1.5) / 1.25, sonic_calls[1][1], places=6)

	def test_render_skips_empty_and_punctuation_only_chunks(self):
		res = os.path.join(os.path.dirname(os.path.dirname(HERE)), "android", "test", "resources")
		tv_cfg = natural.Config("ru_RU-tiny_vanya_f-medium", os.path.join(res, "tiny_vanya_f.onnx.json"))
		indic_cfg = natural.Config("hi_IN-tiny_voca_indic-medium", os.path.join(res, "tiny_voca_indic_hi.onnx.json"))

		with tempfile.TemporaryDirectory() as d:
			kpath = os.path.join(d, "kitten.onnx.json")
			with open(kpath, "w", encoding="utf-8") as f:
				json.dump({
					"audio": {"sample_rate": 24000, "quality": "medium"},
					"espeak": {"voice": "en-us"},
					"phoneme_type": "kitten",
					"language": {"code": "en_US", "family": "en"},
					"phoneme_id_map": {" ": [16], ",": [3], ".": [4], "a": [43], "o": [57]},
				}, f)
			k_cfg = natural.Config("en_US-kitten_eleanor-medium", kpath)
			p_cfg = natural.Config("pt_BR-paradee_alex-medium", kpath)
			p_cfg.kind = "paradee"

		run_calls = []

		class FakeSession:
			inputs = ("tokens", "stress", "voice", "speed", "pitch_shift", "pitch_range")
			outputs = ("audio",)
			def run(self, feeds, want):
				run_calls.append(feeds)
				return {"audio": "ok"}

		tv = natural.TinyVocaVoice.__new__(natural.TinyVocaVoice)
		tv.config, tv.session, tv.nv = tv_cfg, FakeSession(), None
		tv.noise = (1.0, 1.0)
		tv.keys = sorted((k for k in tv_cfg.ids if not k.startswith("<") and k not in "_^$"), key=len, reverse=True)

		tv_in = natural.TinyVocaVoice.__new__(natural.TinyVocaVoice)
		tv_in.config, tv_in.session, tv_in.nv, tv_in.noise = indic_cfg, FakeSession(), None, (1.0, 1.0)

		kv = natural.KittenVoice.__new__(natural.KittenVoice)
		kv.config, kv.session, kv.nv, kv.styles = k_cfg, FakeSession(), None, b"\x00" * (256 * 4 * 4)

		pv = natural.ParadeeVoice.__new__(natural.ParadeeVoice)
		pv.config, pv.session, pv.nv = p_cfg, FakeSession(), None

		from unittest import mock
		with mock.patch.object(natural.Tensor, "make", staticmethod(lambda *a, **k: "T")):
			for voice in (tv, tv_in, kv, pv):
				for empty in ("", ".", "...", ", . ! ?"):
					self.assertIsNone(voice.render(empty, 1.0), f"{type(voice).__name__} {empty!r}")
			self.assertEqual(0, len(run_calls))

			# Real phonemes (including ID 10 when TinyVoca assigns a phoneme to 10) must still synthesize.
			first_phone_key = next(k for k in tv_cfg.ids if not k.startswith("<") and k not in tv._NON_SPEECH_KEYS)
			self.assertTrue(tv._has_speech([tv_cfg.ids["^"][0], tv_cfg.ids[first_phone_key][0], tv_cfg.ids["$"][0]]))
			self.assertEqual("ok", kv.render("a", 1.0))
			self.assertEqual("ok", pv.render("a", 1.0))
			self.assertEqual("ok", tv.render(first_phone_key, 1.0))
			self.assertEqual("ok", tv_in.render("kə", 1.0))
		spoken = len(run_calls)
		# The speaking style moves a tiny-voca voice's pitch less or more, never a tone language's
		with mock.patch.object(natural.Tensor, "make", staticmethod(lambda nv, kind, data, shape: data)):
			for noise, tones, want in ((0.5, None, 0.6), (1.0, None, 1.0), (1.3, None, 1.4), (1.3, {"1": 1}, 1.0)):
				tv.noise, tv_cfg.tones = (noise, 1.0), tones
				self.assertEqual([want], [tv.pitch_range()])
				if not tones:
					tv.render(first_phone_key, 1.0)
					self.assertEqual([want], run_calls[-1]["pitch_range"])
			tv_cfg.tones = None
			self.assertEqual(4, spoken)

		# A letter voice: punctuation alone (a danda, quotes) is never a model run.
		lv = natural.PiperVoice.__new__(natural.PiperVoice)
		lv.config = type("Cfg", (), {"ids": {"_": [0], "^": [0], "$": [0], "।": [5], "'": [6], "क": [7]}})()
		self.assertFalse(lv._has_speech([0, 5, 0, 6, 0]))
		self.assertTrue(lv._has_speech([0, 7, 0, 5, 0]))

		# Verify ID 10 is only treated as non-speech for Kitten/Paradee, not TinyVoca.
		tv_10 = natural.TinyVocaVoice.__new__(natural.TinyVocaVoice)
		tv_10.config = type("Cfg", (), {"ids": {"^": [0], "$": [1], ".": [2], "a": [10]}})()
		self.assertTrue(tv_10._has_speech([0, 10, 2, 1]))

	def test_plan_preserves_character_mode_across_lang_change(self):
		import types
		mod, cmds, _ = self._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		drv._naturalModule = natural
		drv._generation = 1
		drv._language = "en"
		drv._switchLanguages = True
		drv._voiceFor = lambda fam: "en_US-emma_f2-medium" if fam in ("en", "fr") else None
		drv._readsLetters = lambda k: False
		drv._voiceSpeed = {}
		drv._style = "natural"
		drv._speaker = {}
		drv._failed = {}
		drv.pitch = 50
		drv.volume = 100
		drv._player = types.SimpleNamespace(samplesPerSec=22050, play=lambda *a, **k: None, real=types.SimpleNamespace(samplesPerSec=22050), hold=False)
		drv._onIndex = lambda i: None

		plan1 = drv._plan([cmds.CharacterModeCommand(True), cmds.LangChangeCommand("fr"), "ab"])
		self.assertEqual(1, len(plan1.parts))
		self.assertIn('<char state="1">ab', plan1.parts[0])

		plan2 = drv._plan([cmds.CharacterModeCommand(True), "a", cmds.LangChangeCommand("fr"), "b"])
		self.assertEqual(2, len(plan2.parts))
		self.assertIn('<char state="1">a', plan2.parts[0])
		self.assertIn('<char state="1">b', plan2.parts[1])

		plan3 = drv._plan([cmds.CharacterModeCommand(True), cmds.CharacterModeCommand(False), cmds.LangChangeCommand("fr"), "hi"])
		self.assertEqual(1, len(plan3.parts))
		self.assertIsInstance(plan3.parts[0], list)
		self.assertEqual("hi", plan3.parts[0][1][0][1])

	def test_natural_only_keeps_espeak_out(self):
		mod, cmds, _ = self._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		drv._naturalModule = natural
		drv._generation = 1
		drv._language = "en"
		drv._switchLanguages = True
		voices = {"en": "en_US-emma_f2-medium", "te": "te_IN-google-medium"}
		drv._voiceFor = lambda lang: voices.get(natural.family(lang))
		drv._readsLetters = lambda k: False
		drv._whenMixed = {"te": "espeak"}

		def readers(sequence):
			return [p[0] if isinstance(p, list) else "espeak" for p in drv._plan(sequence).parts]

		mixed = ["Hello నమస్కారం and शुक्रिया"]
		letter = [cmds.CharacterModeCommand(True), "a", cmds.CharacterModeCommand(False)]
		self.assertIn("espeak", readers(mixed))
		self.assertEqual(["espeak"], readers(letter))
		# "Keep single letters on eSpeak" off: typed letters too, but never a mark, or it would be silent.
		drv._espeakForCharacters = False
		self.assertEqual([voices["en"]], readers(letter))
		self.assertEqual([voices["en"]], readers(["cap ", *letter, cmds.IndexCommand(1)]))
		self.assertEqual(["espeak"], readers([cmds.CharacterModeCommand(True), ".", cmds.CharacterModeCommand(False)]))
		self.assertEqual(["espeak"], readers(["."]))
		self.assertEqual(["espeak"], readers([cmds.CharacterModeCommand(True), "abc", cmds.CharacterModeCommand(False)]))
		drv._espeakForCharacters = True
		drv._naturalOnly = True
		# Telugu by its own voice; Hindi, which has none, by the voice around it.
		self.assertEqual([voices["en"], voices["te"], voices["en"]], readers(mixed))
		self.assertEqual([voices["en"]], readers(letter))
		self.assertEqual(["espeak"], readers(["\u0941"]))
		self.assertEqual(["espeak"], readers([cmds.LangChangeCommand("fr"), "bonjour monsieur"]))
		# eSpeak is the default voice: the choice does nothing.
		del voices["en"]
		self.assertFalse(drv.naturalOnlyAllowed())
		self.assertIn("espeak", readers(mixed))

	def test_plan_keeps_whitespace_and_merges_adjacent_natural_entries(self):
		import types
		mod, cmds, _ = self._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		drv._naturalModule = natural
		drv._generation = 1
		drv._language = "en"
		drv._switchLanguages = True
		drv._voiceFor = lambda fam: "en_US-emma_f2-medium" if fam == "en" else None
		drv._readsLetters = lambda k: False
		drv._voiceSpeed = {}
		drv._style = "natural"
		drv._speaker = {}
		drv._failed = {}
		drv.pitch = 50
		drv.volume = 100
		drv._player = types.SimpleNamespace(samplesPerSec=22050, play=lambda *a, **k: None, real=types.SimpleNamespace(samplesPerSec=22050), hold=False)
		drv._onIndex = lambda i: None

		merged_plan = drv._plan(["Hello", " ", "world"])
		self.assertEqual(1, len(merged_plan.parts))
		self.assertEqual(1, len(merged_plan.parts[0][1]))
		self.assertEqual("Hello world", merged_plan.parts[0][1][0][1])

		break_plan = drv._plan(["Hello", cmds.BreakCommand(150), " ", "world"])
		self.assertEqual(1, len(break_plan.parts))
		self.assertEqual([("text", "Hello"), ("break", 150), ("text", " world")],
			[(e[0], e[1]) for e in break_plan.parts[0][1]])

		space_char_plan = drv._plan([cmds.CharacterModeCommand(True), " ", cmds.CharacterModeCommand(False)])
		self.assertEqual(1, len(space_char_plan.parts))
		self.assertIsInstance(space_char_plan.parts[0], str)

	def test_per_speaker_levels_edge_fades_and_prefetch(self):
		import ctypes, threading
		v = natural.Voice.__new__(natural.Voice)
		v.levels = {}
		v.config = type("Cfg", (), {"speaker": 0})()
		self.assertIsNone(v.level)
		v.level = 0.08
		v.config.speaker = 1
		self.assertIsNone(v.level)
		v.level = 0.22
		v.config.speaker = 0
		self.assertAlmostEqual(0.08, v.level, places=6)
		v.config.speaker = 1
		self.assertAlmostEqual(0.22, v.level, places=6)

		# _fade_edges ramps trimmed ends cleanly to 0 while preserving interior amplitude.
		edge = (ctypes.c_float * 400)(*([1.0] * 400))
		natural._fade_edges(ctypes.addressof(edge), 10, 390, 20000, fade_in=True, fade_out=True)
		self.assertAlmostEqual(0.0, edge[10], places=6)
		self.assertAlmostEqual(1.0, edge[200], places=6)
		self.assertAlmostEqual(0.0, edge[389], places=6)

		# Engine._speak skips trailing pause after final chunk and overlaps chunk rendering via prefetch.
		buf_storage = []
		fed_chunks = []

		class FakeTensor:
			lead_samples = 0
			def __init__(self, vals):
				self.arr = (ctypes.c_float * len(vals))(*vals)
				buf_storage.append(self.arr)
			def info(self):
				return [len(self.arr)], natural.FLOAT, ctypes.addressof(self.arr), len(self.arr)

		rendered_on = []

		def sonic_process(handle, ptr, count, flush, out_buf, max_out):
			if ptr:
				out_buf[0] = 100
				return 1
			return 0

		def fake_trim(ptr, count, rate, hissy, start, end):
			start._obj.value = 0
			end._obj.value = count

		def fake_level(ptr, count, rms, peak):
			rms._obj.value = 0.15
			peak._obj.value = 0.3

		fake_nv = type("FakeNv", (), {
			"nv_sonic_open": staticmethod(lambda rate, spd, pit, ratio, vol: 1),
			"nv_sonic_close": staticmethod(lambda h: None),
			"nv_sonic_volume": staticmethod(lambda h, v: None),
			"nv_trim_speech": staticmethod(fake_trim),
			"nv_cut_pauses": staticmethod(lambda ptr, count, rate, longest: count),
			"nv_level": staticmethod(fake_level),
			"nv_sonic_process": staticmethod(sonic_process),
			"nv_stop": staticmethod(lambda: None),
		})()

		eng = make_engine(fake_nv)

		voice = natural.PiperVoice.__new__(natural.PiperVoice)
		voice.config = type("Cfg", (), {
			"key": "en_US-emma_f2-medium", "sample_rate": 22050, "speaker": 0,
			"hissy": False, "normal_speed_short_input": False,
		})()
		voice.noise, voice.levels = (1.0, 1.0), {}
		voice.chunks = lambda text: [("first", True), ("second", True)]
		voice.render = lambda chunk, spd: (rendered_on.append((chunk, threading.get_ident())) or FakeTensor([0.1] * 200))

		eng._speak(voice, "hello", 22050, 1.0, 1.0, 1.0, fed_chunks.append, lambda: False)
		# Expect: first PCM (2 bytes), inter-chunk sentence pause (0.30 s, Android parity), second PCM (2 bytes). No trailing pause!
		expected_pause = bytes(2 * int(22050 * 0.30))
		self.assertEqual([b"\x64\x00", expected_pause, b"\x64\x00"], fed_chunks)
		self.assertEqual(["first", "second"], [c for c, _t in rendered_on])
		self.assertNotEqual(threading.get_ident(), rendered_on[1][1])

		# Mid-sentence clause chunk uses 0.08 s pause, scaled by pause_scale.
		fed_chunks.clear()
		voice.chunks = lambda text: [("part1", False), ("part2", True)]
		eng._speak(voice, "hello", 22050, 1.0, 1.0, 1.0, fed_chunks.append, lambda: False, pause_scale=50)
		expected_clause_pause = bytes(2 * int(22050 * 0.08 * 0.5))
		self.assertEqual([b"\x64\x00", expected_clause_pause, b"\x64\x00"], fed_chunks)

		# Single-chunk utterance must emit zero pause bytes.
		fed_chunks.clear()
		voice.chunks = lambda text: [("solo", True)]
		eng._speak(voice, "solo", 22050, 1.0, 1.0, 1.0, fed_chunks.append, lambda: False)
		self.assertEqual([b"\x64\x00"], fed_chunks)

		# Unless it is a sentence and more waits to be said: that follows at once now.
		eng.prepare = lambda *a: None
		for text, following, fed in (("One.", ("v", "two"), 2), ("One.", None, 1), ("one", ("v", "two"), 1)):
			fed_chunks.clear()
			eng._speak(voice, text, 22050, 1.0, 1.0, 1.0, fed_chunks.append, lambda: False, upcoming=lambda: following)
			self.assertEqual([b"\x64\x00", expected_pause][:fed], fed_chunks)
		eng.unload(terminating=True)
		self.assertIsNone(eng._pool)

	def test_dll_trim_speech_and_cut_pauses(self):
		import ctypes
		dll_path = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers", "espeakAdvanced", "x64", "espeak-ng.dll")
		if not os.path.isfile(dll_path):
			self.skipTest("x64 DLL not built yet")
		dll = ctypes.cdll.LoadLibrary(dll_path)
		nv = natural._bind(dll)
		self.assertIsNotNone(getattr(nv, "nv_trim_speech", None))
		self.assertIsNotNone(getattr(nv, "nv_cut_pauses", None))

		# 200 ms of low noise (-22 dB relative to 1.0) before loud speech: a hissy voice keeps 30 ms of it, others 60.
		rate = 10000  # 10 ms frame = 100 samples
		samples = [0.0] * 1000 + [0.08] * 2000 + [1.0] * 2000 + [0.0] * 1000
		buf = (ctypes.c_float * len(samples))(*samples)
		s, e = ctypes.c_int(), ctypes.c_int()
		nv.nv_trim_speech(buf, len(samples), rate, 0, ctypes.byref(s), ctypes.byref(e))
		nv.nv_trim_speech(buf, len(samples), rate, 1, ctypes.byref(ctypes.c_int()), ctypes.byref(e))
		hs = ctypes.c_int()
		nv.nv_trim_speech(buf, len(samples), rate, 1, ctypes.byref(hs), ctypes.byref(e))
		self.assertEqual(2400, s.value)
		self.assertGreaterEqual(hs.value, 2600)
		self.assertLessEqual(hs.value, 3000)

		# nv_cut_pauses compacts a 600 ms silent gap between two 200 ms bursts down to ~250 ms.
		pbuf = (ctypes.c_float * (2000 + 6000 + 2000))(*([1.0] * 2000 + [0.0] * 6000 + [1.0] * 2000))
		new_n = nv.nv_cut_pauses(pbuf, len(pbuf), rate, 250)
		self.assertLess(new_n, len(pbuf))
		self.assertLessEqual(abs(new_n - 6500), 150)

	def test_natural_voice_reads_afresh_after_espeak_was_stopped(self):
		import ctypes
		drivers = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers")
		dll_path = os.path.join(drivers, "espeakAdvanced", "x64", "espeak-ng.dll")
		if not os.path.isfile(dll_path):
			self.skipTest("x64 DLL not built yet")
		dll = ctypes.cdll.LoadLibrary(dll_path)
		self.assertGreater(dll.espeak_Initialize(2, 300, os.fsencode(drivers), 0x8000), 0)
		nv = natural._bind(dll)
		left = [0]

		@ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p)
		def heard(_wav, _count, _events):
			left[0] -= 1
			return int(left[0] <= 0)

		def espeak(ssml, stop_after):
			left[0] = stop_after
			text = f"<speak>{ssml}</speak>".encode() + b"\0"
			dll.espeak_Synth(text, len(text), 0, 1, 0, 0x1011, None, None)

		dll.espeak_SetSynthCallback(heard)
		try:
			dll.espeak_SetVoiceByName(b"en")
			texts = ["Settings window, 3 items.", "Write to <someone@example.com> &amp; wait."]
			fresh = [natural.phoneme_chunks(nv, "en-us", t) for t in texts]
			line = "This option allows you to choose whether the display follows the focus, the caret or both of them. "
			for ssml in (f'<say-as interpret-as="characters">{line * 9}</say-as>', line * 9):
				for stop_after in range(1, 25):
					espeak(ssml, stop_after)
					# Twice: the first text only took what was left over, the next ones were spelled too.
					for _ in range(2):
						self.assertEqual(fresh, [natural.phoneme_chunks(nv, "en-us", t) for t in texts], stop_after)
		finally:
			dll.espeak_SetSynthCallback(None)

	def test_phrase_cache_disk_persistence_and_forget(self):
		with tempfile.TemporaryDirectory() as td:
			cache = natural.PhraseCache(disk_dir=td, disk_admit_after=2)
			key = ("v_disk", 0, 1.0, (1.0, 1.0), "hi")
			t = PhraseCacheTests.FakeTensor([0.15, -0.25, 0.35], lead=1)
			cache.put(key, t, 22050)
			# Second sighting triggers async compressed disk persistence.
			self.assertIsNotNone(cache.get(key))
			cache.close()

			reloaded = natural.PhraseCache(disk_dir=td, disk_admit_after=2)
			hit = reloaded.get(key)
			self.assertIsNotNone(hit)
			self.assertEqual(1, hit.lead_samples)
			self.assertAlmostEqual(0.15, hit.buf[0], places=6)
			self.assertAlmostEqual(-0.25, hit.buf[1], places=6)
			reloaded.forget("v_disk")
			self.assertEqual([], [f for f in os.listdir(td) if f.endswith(".zcache")])
			reloaded.close()

	def test_kitten_opens_the_model_itself_and_drops_saved_copies(self):
		calls = []
		kv = natural.KittenVoice.__new__(natural.KittenVoice)
		kv.nv = None
		kv._opener = lambda *a: calls.append(a)
		with tempfile.TemporaryDirectory() as td:
			model = os.path.join(td, "model.onnx")
			for name in ("model.onnx", "model.onnx.1.31.1.ort", "model.onnx.1.32.0.ort", "other.onnx.1.32.0.ort"):
				open(os.path.join(td, name), "wb").close()
			kv.open(model, 4)
			self.assertEqual(["model.onnx", "other.onnx.1.32.0.ort"], sorted(os.listdir(td)))
			self.assertEqual([(None, model, 4, None, True)], calls)

	def test_shared_sessions_continuation_and_style_cache_key(self):
		import ctypes, threading
		from unittest import mock

		created = []
		closed = []

		class FakeSess:
			def __init__(self, nv, model, threads, opt, fold):
				self.inputs = ("tokens",)
				self.outputs = ("audio",)
				self.key = (model, fold)
				created.append(self.key)
			def close(self):
				closed.append(self.key)

		eng = make_engine(type("Nv", (), {"nv_stop": staticmethod(lambda: None)})())

		with tempfile.TemporaryDirectory() as td:
			shared_onnx = os.path.join(td, "shared.onnx")
			other_onnx = os.path.join(td, "other.onnx")
			open(shared_onnx, "wb").write(b"x")
			open(other_onnx, "wb").write(b"y")
			with mock.patch.object(natural, "Session", FakeSess):
				h1 = eng._open_session(eng.nv, shared_onnx, 1, None, False)
				h2 = eng._open_session(eng.nv, shared_onnx, 1, None, False)
				h3 = eng._open_session(eng.nv, other_onnx, 1, None, False)
			self.assertEqual(2, len(created))
			v1 = type("V", (), {"session": h1})()
			v2 = type("V", (), {"session": h2})()
			v3 = type("V", (), {"session": h3})()
			eng.voices = natural.OrderedDict([("k1", v1), ("k2", v2), ("k3", v3)])
			# Two shared handles + one other handle = 2 distinct models!
			self.assertEqual(2, eng._distinct_models())
			h1.close()
			self.assertEqual(0, len(closed))
			h2.close()
			self.assertEqual(1, len(closed))
			h3.close()
			self.assertEqual(2, len(closed))

		# Pocket punctuation-only skip & continuing comma punctuation
		pv = natural.PocketVoice.__new__(natural.PocketVoice)
		pv.meta = {"append_terminal_punctuation": True, "capitalize_first_letter": True}
		pv.replace = {}
		self.assertEqual((None, 0), pv.prepare("..."))
		self.assertEqual(("Look at,", 5), pv.prepare("look at", end_mark=","))

		# Inline prosody split triggers continuation=True on consecutive text entries in _speakNatural
		mod, cmds, _ = self._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		drv._naturalModule = natural
		drv._generation = 1
		drv._language = "en"
		drv._switchLanguages = True
		drv._voiceFor = lambda fam: "en_US-emma_f2-medium" if fam == "en" else None
		drv._readsLetters = lambda k: False
		drv._voiceSpeed = {}
		drv._style = "natural"
		drv._speaker = {}
		drv._failed = {}
		drv.pitch = 50
		drv.volume = 100
		drv._player = type("P", (), {"samplesPerSec": 22050, "play": lambda *a, **k: None, "real": type("R", (), {"samplesPerSec": 22050, "feed": lambda *a, **k: None})(), "hold": False})()
		drv._onIndex = lambda i: None
		seen_cont = []
		drv._natural = type("Nat", (), {
			"speak": staticmethod(lambda key, val, *a, continuation, **k: seen_cont.append((val, continuation)))
		})()
		mod._engine.getParameter = lambda p, c=1: 175
		plan = drv._plan(["Look at ", cmds.PitchCommand(offset=30), "THAT"])
		drv._speakNatural(plan.parts[0][0], plan.parts[0][1], lambda: False)
		self.assertEqual([("Look at ", True), ("THAT", False)], seen_cont)


class ParityFeaturesTests(unittest.TestCase):
	def test_catalog_matches_android_extra_and_pocket_voices(self):
		root = os.path.dirname(os.path.dirname(HERE))
		assets = os.path.join(root, "android", "assets", "piper")
		with open(os.path.join(assets, "extra_voices.json"), encoding="utf-8") as f:
			extra = json.load(f)
		with open(os.path.join(assets, "pocket_voices.json"), encoding="utf-8") as f:
			pocket = json.load(f)
		with open(naturalStore.CATALOG, encoding="utf-8") as f:
			nv = json.load(f)
		for key in ("en_US-pocket_alba-medium", "en_US-pocket_jane-medium", "hi_IN-kitten_ananya-medium", "de_DE-thorsten_emotional-medium"):
			self.assertIn(key, nv["voices"])
		# The app's Pocket files are for an engine the add-on does not have.
		self.assertFalse([p for v in nv["voices"].values() for p in v["files"] if p.endswith(".gguf")])
		missing = (set(extra) | set(pocket)) - set(nv["voices"])
		self.assertEqual({"ur_PK-aegis_female-medium", "ur_PK-fasih-medium"}, missing)
		with open(os.path.join(assets, "personal_voices.json"), encoding="utf-8") as f:
			personal = json.load(f)
		self.assertFalse(set(personal) & set(nv["voices"]))

	def test_spellout_tashkeel_phrase_pauses_hinglish_and_lithuanian(self):
		try:
			import naturalText
		except ImportError:
			from synthDrivers.espeakAdvanced import naturalText
		# CLDR Spellout for Hindi & English cardinals
		hi_words = naturalText.number_words("hi")
		en_words = naturalText.number_words("en")
		self.assertIsNotNone(hi_words)
		self.assertIsNotNone(en_words)
		self.assertIn("सेब", hi_words("25 सेब"))
		self.assertNotIn("25", hi_words("25 सेब"))
		self.assertEqual("twenty five apples", en_words("25 apples"))
		# A decimal point is a word; "1.2.3" keeps its dots.
		self.assertEqual("तीन दशमलव एक चार मीटर", hi_words("3.14 मीटर"))
		self.assertEqual("three point five", en_words("3.5"))
		self.assertEqual("एक . दो . तीन", hi_words("1.2.3"))
		self.assertEqual("दो .", hi_words("2."))
		# Tashkeel vowel detection: one mark in plain text is not a vowelled text
		self.assertTrue(naturalText.Tashkeel.is_vowelled("مَرْحَبًا"))
		self.assertFalse(naturalText.Tashkeel.is_vowelled("مرحبا"))
		self.assertFalse(naturalText.Tashkeel.is_vowelled("غالبًا عادة من أقل"))
		# PhrasePauses
		long_en = "We walked down the empty street yesterday and found a tiny coffee shop near the station"
		self.assertEqual(
			"We walked down the empty street yesterday, and found a tiny coffee shop near the station",
			naturalText.phrase_pauses(long_en, "en"),
		)
		# Hinglish
		out_h = naturalText.HinglishReader.process("aap kaise ho")
		self.assertTrue(any(0x0900 <= ord(c) <= 0x097F for c in out_h))
		# LithuanianPhonemes: vocative lengthening on mama + dictionary circumflex on labas
		lt = naturalText.LithuanianPhonemes.shared()
		self.assertIsNotNone(lt)
		ipa = lt.sentence("mama, labas!", lambda w: {"mama": "mˈama", "labas": "lˈabas"}.get(w, w))
		self.assertIn("ˈmaːːma", ipa)
		self.assertIn("ˌlabas", ipa)

	def test_split_and_alignment_protobuf_helpers(self):
		try:
			import naturalSplit
		except ImportError:
			from synthDrivers.espeakAdvanced import naturalSplit
		# Build a minimal valid ModelProto -> GraphProto with encoder -> /dec/conv_pre -> decoder Conv + Ceil
		def field_bytes(num, wire, payload):
			return naturalSplit._varint((num << 3) | wire) + (
				naturalSplit._varint(len(payload)) + payload if wire == 2 else payload
			)

		def make_node(name, op, inputs, outputs):
			parts = [field_bytes(1, 2, x.encode()) for x in inputs]
			parts += [field_bytes(2, 2, x.encode()) for x in outputs]
			parts.append(field_bytes(3, 2, name.encode()))
			parts.append(field_bytes(4, 2, op.encode()))
			return b"".join(parts)

		def make_vi(name):
			return field_bytes(1, 2, name.encode())

		n1 = make_node("/enc/dp", "Ceil", ["dur_raw"], ["durs"])
		n2 = make_node("/enc/flow", "Add", ["durs"], ["z_p"])
		n3 = make_node("/dec/conv_pre/Conv", "Conv", ["z_p"], ["h0"])
		n4 = make_node("/dec/ups/ConvTranspose", "ConvTranspose", ["h0"], ["output"])
		graph = b"".join([
			field_bytes(11, 2, make_vi("input")),
			field_bytes(1, 2, n1),
			field_bytes(1, 2, n2),
			field_bytes(1, 2, n3),
			field_bytes(1, 2, n4),
			field_bytes(12, 2, make_vi("output")),
		])
		model = field_bytes(7, 2, graph)
		with tempfile.TemporaryDirectory() as td:
			src = os.path.join(td, "model.onnx")
			aligned = os.path.join(td, "aligned.onnx")
			enc = os.path.join(td, "enc.onnx")
			dec = os.path.join(td, "dec.onnx")
			open(src, "wb").write(model)
			self.assertTrue(naturalSplit.add_duration_output(src, aligned))
			self.assertFalse(naturalSplit.add_duration_output(aligned, aligned + ".2"))
			self.assertTrue(naturalSplit.split_vits(src, enc, dec))
			self.assertTrue(os.path.isfile(enc) and os.path.isfile(dec))
			self.assertGreater(os.path.getsize(enc), 0)
			self.assertGreater(os.path.getsize(dec), 0)

	def test_script_runs_sensitivity_and_script_overrides(self):
		# Phrases absorbs single foreign word, keeps 2+ words
		self.assertEqual(
			[("en", "Hello दुनिया world")],
			natural.script_runs("Hello दुनिया world", "en", sensitivity="phrases"),
		)
		self.assertEqual(
			[("en", "Hello"), ("hi", " नमस्ते दुनिया"), ("en", " world")],
			natural.script_runs("Hello नमस्ते दुनिया world", "en", sensitivity="phrases"),
		)
		# Script choice overrides Cyrillic -> uk
		self.assertEqual(
			[("en", "See"), ("uk", " Привіт світ")],
			natural.script_runs("See Привіт світ", "en", script_choices={"cyr": "uk"}),
		)

	def test_dll_audio_optimizer_and_script_language(self):
		import ctypes
		dll_path = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers", "espeakAdvanced", "x64", "espeak-ng.dll")
		if not os.path.isfile(dll_path):
			self.skipTest("x64 DLL not built yet")
		dll = ctypes.cdll.LoadLibrary(dll_path)
		nv = natural._bind(dll)
		self.assertIsNotNone(getattr(nv, "nv_audio_opt_open", None))
		self.assertIsNotNone(getattr(nv, "nv_set_script_language", None))
		ao = nv.nv_audio_opt_open(22050, 2, 175, 0)
		self.assertTrue(ao)
		samples = (ctypes.c_short * 256)(*[12000 if (i % 4 < 2) else -12000 for i in range(256)])
		nv.nv_audio_opt_process(ao, samples, 256)
		tail = (ctypes.c_short * 64)()
		tail_n = nv.nv_audio_opt_finish(ao, tail, 64)
		self.assertEqual(64, tail_n)
		nv.nv_audio_opt_close(ao)

	def test_exported_pocket_voices_import(self):
		"""A voice from Pocket's own export: the filled part of each layer's table, and the model fetched once."""
		import hashlib, struct
		import naturalImport
		model = naturalImport._maps()["pocket"]

		def export(layers=8, heads=8, positions=5, used=3):
			size = positions * heads * 64
			head, data = {}, struct.pack("<q", used)
			for i in range(layers):
				name = f"transformer.layers.{i}.self_attn/"
				head[name + "offset"] = {"dtype": "I64", "shape": [1], "data_offsets": [0, 8]}
				table = [i * 100 + kv * 10 + p if p < used else float("nan")
					for kv in range(2) for p in range(positions) for _d in range(heads * 64)]
				head[name + "cache"] = {"dtype": "F32", "shape": [2, 1, positions, heads, 64],
					"data_offsets": [len(data), len(data) + size * 8]}
				data += struct.pack(f"<{size * 2}f", *table)
			text = json.dumps(head).encode()
			return struct.pack("<Q", len(text)) + text + data

		state = naturalImport.pocket_state(export(), model)
		values = struct.unpack(f"<{len(state) // 2}e", state)
		self.assertEqual(8 * 2 * 3 * 512, len(values))
		self.assertEqual((2, 10, 712), (values[2 * 512], values[3 * 512], values[-1]))
		for bad in (export(layers=6, heads=16), export(heads=2), export(used=0), export(used=6), export()[:9000], b"", b"x" * 99):
			with self.assertRaisesRegex(ValueError, model["model"]):
				naturalImport.pocket_state(bad, model)
		with tempfile.TemporaryDirectory() as d:
			st = naturalStore.Store(d)
			fetched = []

			def fetch(url, md5, size, progress, cancel, **kw):
				fetched.append(url)
				os.makedirs(st.shared_dir, exist_ok=True)
				path = os.path.join(st.shared_dir, md5)
				open(path, "wb").close()
				return path

			picked = []
			for name in ("My German friend", "anna"):
				picked.append(os.path.join(d, name + ".safetensors"))
				with open(picked[-1], "wb") as f:
					f.write(export(used=3 if name == "anna" else 4))
			with mock.patch.object(st, "_fetch", fetch):
				done, failed = st.import_voices(picked)
			self.assertEqual([], failed)
			self.assertEqual(["en_US-my_german_friend-imported", "en_US-anna-imported"], [k for k, _c in done])
			self.assertTrue(all(u.startswith(st.RELEASES) for u in fetched))
			self.assertEqual(hashlib.md5(state).hexdigest(), os.path.basename(st.path("en_US-anna-imported", "voice.bin")))
			self.assertTrue(st.path("en_US-anna-imported", "decoder.onnx"))
			with mock.patch.object(st, "_fetch", side_effect=OSError("offline")):
				_done, failed = st.import_voices(picked[:1] and [picked[0]])
			self.assertIsInstance(failed[0][1], OSError)  # the page says to check the internet

	def test_pocket_reads_digits_of_every_script(self):
		self.assertEqual("Room 12, 34 and 56.", natural.ascii_digits("Room १२, ٣٤ and ۵۶."))
		self.assertEqual("x² é", natural.ascii_digits("x² é"))
		voice = natural.PocketVoice.__new__(natural.PocketVoice)
		self.assertIn("12", "".join(str(c) for c in voice.chunks("Room १२.")))

	def test_store_import_voice_and_driver_plan_digits(self):
		import types, zipfile
		with tempfile.TemporaryDirectory() as td:
			st = naturalStore.Store(td)
			src_dir = os.path.join(td, "src")
			os.makedirs(src_dir)
			m_p = os.path.join(src_dir, "te_IN-custom_local-medium.onnx")
			c_p = os.path.join(src_dir, "te_IN-custom_local-medium.onnx.json")
			open(m_p, "wb").write(b"fake-onnx")
			with open(c_p, "w", encoding="utf-8") as f:
				json.dump({"phoneme_type": "text", "language": {"code": "te_IN", "family": "te"}, "phoneme_id_map": {}}, f)
			key, _cfg = st.import_voice([m_p, c_p])
			self.assertEqual("te_IN-custom_local-medium", key)
			self.assertIn(key, st.installed())
			# Zip import works too
			z_p = os.path.join(src_dir, "ta_IN-zipvoice-medium.zip")
			with zipfile.ZipFile(z_p, "w") as zf:
				zf.writestr("ta_IN-zipvoice-medium.onnx", b"fake-ta-onnx")
				zf.writestr("ta_IN-zipvoice-medium.onnx.json", json.dumps({"phoneme_type": "espeak", "language": {"code": "ta_IN", "family": "ta"}, "phoneme_id_map": {}}))
			zkey, _ = st.import_voice(z_p)
			self.assertEqual("ta_IN-zipvoice-medium", zkey)
			# Reloading Store preserves imported voices
			st2 = naturalStore.Store(td)
			self.assertIn(key, st2.installed())
			self.assertIn(zkey, st2.installed())

		helper = DriverPlanAndPanelTests("_load_package_modules")
		mod, _cmds, _ = helper._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		drv._naturalModule = natural
		drv._generation = 1
		drv._language = "hi"
		drv._switchLanguages = True
		drv._voiceFor = lambda fam: "hi_IN-priyamvada-medium" if fam == "hi" else None
		drv._readsLetters = lambda k: k == "hi_IN-priyamvada-medium"
		drv._voiceSpeed = {}
		drv._style = "natural"
		drv._speaker = {}
		drv._failed = {}
		drv.pitch = 50
		drv.volume = 100
		drv._player = types.SimpleNamespace(samplesPerSec=22050, play=lambda *a, **k: None, real=types.SimpleNamespace(samplesPerSec=22050, feed=lambda *a, **k: None), hold=False, bypass_optimizer=False)
		plan = drv._plan(["मेरे पास 25 सेब हैं"])
		self.assertEqual(1, len(plan.parts))
		self.assertIsInstance(plan.parts[0], list)

		# espeakForCharacters=False lets lone char go to natural voice
		drv._espeakForCharacters = False
		plan_ch = drv._plan(["अ"])
		self.assertEqual(1, len(plan_ch.parts))
		self.assertIsInstance(plan_ch.parts[0], list)

		# global naturalSpeed applies when per-voice speed is unset
		drv._naturalSpeed = 125
		seen_spd = []
		drv._natural = type("N", (), {
			"speak": staticmethod(lambda k, v, sr, spd, *a, **kw: seen_spd.append((spd, kw.get("pause_scale")))),
			"stop": staticmethod(lambda: None),
		})()
		mod._engine.getParameter = lambda p, c=1: 175
		drv._pauseScale = 75
		drv._speakNatural("hi_IN-priyamvada-medium", [("text", "नमस्ते", "<s/>", (1.0, 1.0, 1.0))], lambda: False)
		self.assertAlmostEqual(1.25, seen_spd[0][0], places=4)
		self.assertEqual(75, seen_spd[0][1])

		# smoothHarmonics + betterPronunciation bitwise OR & pauseScale driver params
		params_set = []
		mod._engine.setParameter = lambda p, v, r=0: params_set.append((p, v))
		drv._set_smoothHarmonics(True)
		drv._set_betterPronunciation(True)
		drv._set_pauseScale(80)
		self.assertIn((8, 1), params_set)
		self.assertIn((8, 3), params_set)
		self.assertIn((11, 80), params_set)

		# AudioOptimizer Player wrapper filters eSpeak audio & emits fade tail
		dll_path = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers", "espeakAdvanced", "x64", "espeak-ng.dll")
		if os.path.isfile(dll_path):
			import ctypes
			nv = natural._bind(ctypes.cdll.LoadLibrary(dll_path))
			fed = []
			real_p = type("R", (), {"samplesPerSec": 22050, "feed": staticmethod(lambda d, *a, **k: fed.append(d)), "idle": staticmethod(lambda: None)})()
			pl = mod._Player(real_p)
			pl.nv = nv
			pl.prepare_utterance(2, 175, False)
			pl.apply_pending()  # the engine thread applies it before feeding
			raw_pcm = (ctypes.c_short * 256)(*[12000] * 256)
			pl.feed(bytes(raw_pcm))
			pl.idle()
			self.assertEqual(2, len(fed))
			self.assertEqual(128, len(fed[1]))
			# As NVDA's eSpeak callback feeds: a pointer with its size in bytes.
			pl.feed(ctypes.cast(raw_pcm, ctypes.c_void_p), 2 * len(raw_pcm), None)
			self.assertEqual(512, len(fed[2]))
			pl.feed(None, size=0)
			pl._close_ao()

	def test_split_streaming_render_pieces(self):
		import ctypes
		pv = natural.PiperVoice.__new__(natural.PiperVoice)
		pv.nv = None
		pv.decode_speed = 8.0
		pv.noise = (1.0, 1.0)
		pv.tashkeel = None
		pv._lt = None
		pv._spell = None
		pv.config = type("Cfg", (), {
			"key": "en_US-amy-medium", "sample_rate": 22050, "hop_length": 256,
			"reads_letters": False, "length_scale": 1.0, "noise_scale": 0.667, "noise_w": 0.8,
			"speaker": 0, "ids": {"^": [1], "_": [0], "$": [2], "a": [10], " ": [3], "b": [11]},
			"spellings": [], "clusters": [], "lead_in": False, "short_chunks": False, "final_stop": False,
		})()
		pv.levels = {0: 0.15}

		class FakeTensor:
			def __init__(self, floats, shape):
				self.buf = (ctypes.c_float * len(floats))(*floats)
				self.shape = shape
			def info(self):
				return self.shape, natural.FLOAT, ctypes.addressof(self.buf), len(self.buf)

		# ids for "a b a" = [^, _, a, _,  , _, b, _,  , _, a, _, $] -> 13 tokens, 360 frames (~4.2s)
		durs = [5.0, 5.0, 100.0, 5.0, 5.0, 5.0, 110.0, 5.0, 5.0, 5.0, 100.0, 5.0, 5.0]
		lat = [0.25] * 360
		pv.session = type("Enc", (), {
			"inputs": ("input", "input_lengths", "scales"),
			"outputs": ("z", "durations"),
			"run": staticmethod(lambda feeds, outs=None: {"z": FakeTensor(lat, [1, 1, 360]), "durations": FakeTensor(durs, [1, len(durs)])}),
		})()
		decoded_spans = []
		pv.decoder = type("Dec", (), {
			"inputs": ("z",),
			"outputs": ("output",),
			"run": staticmethod(lambda feeds, outs=None: decoded_spans.append(feeds["z"].shape[2]) or {"output": FakeTensor([0.1] * (feeds["z"].shape[2] * 256), [1, 1, feeds["z"].shape[2] * 256])}),
		})()
		with mock.patch.object(natural.Tensor, "make", side_effect=lambda nv, tp, vals, shp: FakeTensor(list(vals) if tp == natural.FLOAT else [], shp)):
			emitted = []
			whole = pv.render_pieces("a b a", 1.0, 1.0, lambda t, f, l: emitted.append((t.info()[3], f, l)), lambda: False)
		self.assertGreaterEqual(len(emitted), 2)
		self.assertTrue(emitted[0][1])
		self.assertTrue(emitted[-1][2])
		self.assertGreater(whole.info()[3], 0)


class AuditFixTests(unittest.TestCase):
	"""Regression tests for the hidden-flaw audit (Dec 2026)."""

	def test_abbreviation_boundaries(self):
		self.assertEqual(["He works for Acme Inc.", "He likes it."],
			natural.text_sentences("He works for Acme Inc. He likes it."))
		self.assertEqual(["Option A.", "Next option here."],
			natural.text_sentences("Option A. Next option here."))
		self.assertEqual(["Pi is 3.14 approx.", "Next sentence here."],
			natural.text_sentences("Pi is 3.14 approx. Next sentence here."))
		# Titles and continuations still do not split.
		self.assertEqual(["Dr. Smith paid Rs. 3.5 million in U.S. dollars!", "Next?"],
			natural.text_sentences("Dr. Smith paid Rs. 3.5 million in U.S. dollars! Next?"))
		self.assertEqual(["J. R. Smith went home.", "It was late."],
			natural.text_sentences("J. R. Smith went home. It was late."))

	def test_spaceless_text_is_hard_cut(self):
		text = "漢字" * 300
		pieces = natural._split_sentence_budget(text, 270)
		self.assertGreater(len(pieces), 1)
		self.assertTrue(all(len(p) <= 270 for p in pieces))

	def test_letter_voice_chunks_are_capped(self):
		pv = natural.PiperVoice.__new__(natural.PiperVoice)
		pv.config = type("C", (), {
			"reads_letters": True, "short_chunks": False, "final_stop": False,
		})()
		pv._spell = None
		long_text = "word " * 200
		chunks = pv.chunks(long_text.strip())
		self.assertGreater(len(chunks), 1)
		self.assertTrue(all(len(c) <= 270 for c, _e in chunks))

	def test_indic_sentences_without_a_space_are_separated(self):
		from naturalText import separate_indic_sentences
		for text, expected in (
			("నేను వెళ్ళాను.తర్వాత తిన్నాను.", "నేను వెళ్ళాను. తర్వాత తిన్నాను."),
			("వచ్చారా?మాట్లాడారు!సరే", "వచ్చారా? మాట్లాడారు! సరే"),
			("वह घर गया है.फिर सो गया", "वह घर गया है. फिर सो गया"),
			("ಅವನು ಬಂದನು.ನಂತರ ಹೋದನು", "ಅವನು ಬಂದನು. ನಂತರ ಹೋದನು"),
			# Initials, abbreviations, numbers and other scripts stay.
			("ఎన్.టి.రామారావు", "ఎన్.టి.రామారావు"),
			("डॉ.राम एम.ए. पास", "डॉ.राम एम.ए. पास"),
			("எம்.ஜி.ஆர்", "எம்.ஜி.ஆர்"),
			("5.5 शाम.com file.txt", "5.5 शाम.com file.txt"),
		):
			self.assertEqual(expected, separate_indic_sentences(text))

	def test_hinglish_leaves_names_to_one_voice(self):
		from naturalText import HinglishReader
		for text in ("Pooja Hegde", "priya verma", "Call Priya", "Bank of Baroda", "new message from kavita"):
			self.assertEqual(text, HinglishReader.process(text))
		self.assertEqual("मैं ऑफिस जा रहा हूं", HinglishReader.process("main office ja raha hoon"))
		self.assertEqual("Pooja Hegde कल आयेगी क्या", HinglishReader.process("Pooja Hegde kal aayegi kya"))
		self.assertEqual("सुनीता देवी का नंबर भेजो", HinglishReader.process("Sunita Devi ka number bhejo"))

	def test_hinglish_keeps_repeated_punctuation(self):
		import re as _re
		from naturalText import HinglishReader
		for text in ["Wait... yeh wala hai", "Test!! Really yeh wala hai", "Kya hua?! Yeh wala hai..."]:
			out = HinglishReader.process(text)
			self.assertEqual(_re.findall(r"[.!?]+", text), _re.findall(r"[.!?]+", out), text)

	def test_spellout_radix_zero_rule_is_skipped(self):
		from naturalText import Spellout
		sp = Spellout("%spellout-numbering:\n0: zero;\n100/0: broken<;>;\n100: hundred;")
		self.assertIn("%spellout-numbering", sp.sets)

	def test_tensor_info_rejects_negative_count(self):
		class FakeNv:
			def nv_tensor_data(self, handle, shape, rank, typ, data):
				return -1
			def nv_release(self, handle):
				pass
		t = natural.Tensor(FakeNv(), 1)
		with self.assertRaises(natural.NaturalError):
			t.info()
		with self.assertRaises(natural.NaturalError):
			t.floats()

	def test_phrase_cache_forget_blocks_pending_disk_write(self):
		import time
		with tempfile.TemporaryDirectory() as td:
			cache = natural.PhraseCache(disk_dir=td, disk_admit_after=1)
			key = ("v_gone", 0, 1.0, (1.0, 1.0), "hi")
			t = PhraseCacheTests.FakeTensor([0.15, -0.25, 0.35])
			cache.put(key, t, 22050)
			cache.forget("v_gone")
			time.sleep(0.5)
			self.assertEqual([], [n for n in os.listdir(td) if n.endswith(".zcache")])
			cache.close()

	def test_sample_rejects_non_mp3_and_remove_deletes_sample(self):
		class FakeResp:
			def __init__(self, data):
				self.data, self.at = data, 0
			def __enter__(self):
				return self
			def __exit__(self, *args):
				return False
			def read(self, n=-1):
				out = self.data[self.at:self.at + (n if n > 0 else len(self.data))]
				self.at += len(out)
				return out
		with tempfile.TemporaryDirectory() as td:
			st = naturalStore.Store(td)
			key = next(k for k, v in st.voices.items() if v.get("sample_url"))
			with mock.patch.object(naturalStore, "_open", return_value=FakeResp(b"<html>not audio</html>")):
				with self.assertRaises(IOError):
					st.sample(key)
			self.assertFalse(os.path.isfile(os.path.join(td, "samples", key + ".mp3")))
			# A good cached sample is deleted with its voice.
			os.makedirs(os.path.join(td, "samples"), exist_ok=True)
			with open(os.path.join(td, "samples", key + ".mp3"), "wb") as f:
				f.write(b"ID3fake")
			st.remove(key)
			self.assertFalse(os.path.isfile(os.path.join(td, "samples", key + ".mp3")))

	def test_import_rejects_dotdot_key_and_duplicate_zip_entries(self):
		with tempfile.TemporaryDirectory() as td:
			st = naturalStore.Store(td)
			src = os.path.join(td, "src")
			os.makedirs(src)
			# Its key would start with "..": refused ("...onnx" alone gives the
			# harmless one-component key "xx-..-medium").
			with open(os.path.join(src, "..-x.onnx"), "wb") as f:
				f.write(b"fake")
			with open(os.path.join(src, "model.onnx.json"), "w", encoding="utf-8") as f:
				json.dump({"phoneme_type": "text", "language": {"code": "xx", "family": "xx"}, "phoneme_id_map": {}}, f)
			with self.assertRaises(ValueError):
				st.import_voice([os.path.join(src, "..-x.onnx"), os.path.join(src, "model.onnx.json")])
			import zipfile
			zp = os.path.join(src, "dup.zip")
			with zipfile.ZipFile(zp, "w") as zf:
				zf.writestr("a/model.onnx", b"one")
				zf.writestr("b/model.onnx", b"two")
				zf.writestr("model.onnx.json", "{}")
			with self.assertRaises(ValueError):
				st.import_voice(zp)

	def test_hindi_translation_is_complete(self):
		try:
			from babel.messages.extract import extract_from_file
			from babel.messages.pofile import read_po
		except ImportError:
			self.skipTest("needs Babel, as scons does")
		addon = os.path.join(os.path.dirname(HERE), "addon")
		with open(os.path.join(addon, "locale", "hi", "LC_MESSAGES", "nvda.po"), "rb") as f:
			hindi = read_po(f, abort_invalid=True)
		folder = os.path.join(addon, "synthDrivers", "espeakAdvanced")
		used = {m[1] for name in os.listdir(folder) if name.endswith(".py")
			for m in extract_from_file("python", os.path.join(folder, name))}
		self.assertEqual([], sorted(m for m in used if m not in hindi or not hindi[m].string))

	def test_several_voices_import_at_once(self):
		"""Pairs by name and whole archives, a bad one named, as in Android's VoiceImportTest."""
		config = json.dumps({"phoneme_id_map": {"_": [0], "^": [1], "$": [2], "a": [3]}, "phoneme_type": "espeak",
			"espeak": {"voice": "vi"}, "audio": {"sample_rate": 22050}, "language": {"code": "vi_VN", "family": "vi"}})
		with tempfile.TemporaryDirectory() as d, tempfile.TemporaryDirectory() as root:
			paths = []
			for name in ("a-x", "b-x"):
				for suffix, text in ((".onnx", name), (".onnx.json", config)):
					paths.append(os.path.join(d, name + suffix))
					with open(paths[-1], "w", encoding="utf-8") as f:
						f.write(text)
			with zipfile.ZipFile(os.path.join(d, "c.zip"), "w") as z:
				z.writestr("c-x.onnx", "c")
				z.writestr("c-x.onnx.json", config)
			with zipfile.ZipFile(os.path.join(d, "bad.zip"), "w") as z:
				z.writestr("readme.txt", "no voice")
			store = naturalStore.Store(root)
			done, failed = store.import_voices(paths + [os.path.join(d, "c.zip")])
			self.assertEqual({"a-x", "b-x", "c-x"}, {key for key, cfg in done})
			self.assertEqual([], failed)
			self.assertTrue(all(store.is_installed(key) for key, cfg in done))
			with open(os.path.join(d, "lonely.onnx"), "w") as f:
				f.write("x")
			done, failed = store.import_voices(paths + [os.path.join(d, "lonely.onnx"), os.path.join(d, "bad.zip")])
			self.assertEqual({"a-x", "b-x"}, {key for key, cfg in done})  # the same files again: no "a-x_2"
			self.assertEqual(3, len(store.installed()))
			self.assertEqual({"lonely.onnx", "bad.zip"}, {name for name, error in failed})

	def test_voices_of_one_model_import_side_by_side(self):
		"""One model with a config for each of its voices: none takes another's place; the same one again does."""
		with tempfile.TemporaryDirectory() as d, tempfile.TemporaryDirectory() as root:
			paths = []
			for speaker, name in enumerate(("a-x", "b-x", "c-x")):
				config = json.dumps({"phoneme_id_map": {"_": [0], "^": [1], "$": [2], "a": [3]}, "phoneme_type": "espeak",
					"espeak": {"voice": "vi"}, "audio": {"sample_rate": 22050}, "default_speaker_id": speaker,
					"language": {"code": "vi_VN", "family": "vi"}})
				for suffix, text in ((".onnx", "one model"), (".onnx.json", config)):
					paths.append(os.path.join(d, name + suffix))
					with open(paths[-1], "w", encoding="utf-8") as f:
						f.write(text)
			store = naturalStore.Store(root)
			for _ in range(2):
				done, failed = store.import_voices(paths)
				self.assertEqual([], failed)
				self.assertEqual({"a-x", "b-x", "c-x"}, {key for key, cfg in done})
				self.assertEqual(3, len(store.installed()))

	def test_imports_other_makers_files(self):
		import io, struct, tarfile, zipfile
		import naturalImport

		def field(number, data):
			size, out = len(data), bytes([number << 3 | 2])
			while size > 127:
				out += bytes([size & 127 | 128])
				size >>= 7
			return out + bytes([size]) + data

		def onnx(inputs, outputs=("audio",), meta=()):
			graph = b"".join(field(11, field(1, n.encode())) for n in inputs)
			graph += b"".join(field(12, field(1, n.encode())) for n in outputs)
			return field(7, graph) + b"".join(field(14, field(1, k.encode()) + field(2, v.encode())) for k, v in meta)

		tiny = onnx(("tokens", "stress", "voice", "speed", "pitch_shift", "pitch_range"))
		here = os.path.dirname(os.path.abspath(__file__))
		with tempfile.TemporaryDirectory() as td:
			st = naturalStore.Store(os.path.join(td, "store"))

			def write(name, data):
				path = os.path.join(td, name)
				with open(path, "wb") as f:
					f.write(data if isinstance(data, bytes) else data.encode("utf-8"))
				return path

			# The app's own cases: both importers must write the same respellings.
			with open(os.path.join(here, "..", "..", "android", "test", "resources", "tiny_voca_import_cases.json"), encoding="utf-8") as f:
				cases = json.load(f)
			model = write("model.onnx", tiny)
			for case in cases:
				settings = write("settings.json", case["settings"])
				with self.assertRaises(naturalImport.LanguageNeeded):
					st.import_voice([model, settings])
				key, cfg = st.import_voice([model, settings], case["language"])
				self.assertEqual(case["expected"]["voice"], cfg["espeak"]["voice"], case["name"])
				self.assertEqual(case["expected"]["speakers"], cfg["num_speakers"], case["name"])
				self.assertEqual(case["expected"]["replace"], cfg["tiny_voca"]["replace"], case["name"])
				self.assertEqual(case["expected"]["fallback"], cfg["tiny_voca"]["fallback"], case["name"])
				self.assertIn(key, st.installed())
			more = write("more.onnx", onnx(("tokens", "stress", "voice", "speed", "pitch_shift", "pitch_range", "noise")))
			with self.assertRaises(ValueError):
				st.import_voice([more, settings], "pt")

			# Paradee, the app's own cases too: with its files or the model alone.
			with open(os.path.join(here, "..", "..", "android", "test", "resources", "paradee_import_cases.json"), encoding="utf-8") as f:
				cases = json.load(f)
			for case in cases:
				picked = [write(case["model"], onnx(("input_ids", "speed", "voice")[:3 if case["several"] else 2], ("waveform",)))]
				picked += [write(n, json.dumps(d)) for n, d in case["files"].items()]
				if case["asked"]:
					with self.assertRaises(naturalImport.LanguageNeeded):
						st.import_voice(picked)
				key, cfg = st.import_voice(picked, case["asked"])
				want = case["expected"]
				self.assertEqual(want["voice"], cfg["espeak"]["voice"], case["name"])
				self.assertEqual(want["code"], cfg["language"]["code"], case["name"])
				self.assertEqual(want["default"], cfg["default_speaker_id"], case["name"])
				self.assertEqual({n: i for i, n in enumerate(want["speakers"])}, cfg["speaker_id_map"], case["name"])
				ids = cfg["phoneme_id_map"]
				self.assertEqual([[0], [0], [0], [156]], [ids[s] for s in "_^$ˈ"], case["name"])
				self.assertEqual({k: [v] for k, v in want["more"].items()},
					{k: ids[k] for k in ("ɭ", "ʉ") if k in ids}, case["name"])

			# Japanese tiny-voca brings the dictionary our own Japanese voices read kanji with.
			settings = write("settings.json", json.dumps({"symbols": ["<pad>", "<bos>", "<eos>", "<sp>", ".", "a"]}))
			with mock.patch.object(st, "_fetch_published", side_effect=lambda info: st._store_shared(write("x.dic", info["path"]))):
				key, cfg = st.import_voice([model, settings], "ja")
			self.assertEqual(st.KANJI[1], cfg["tiny_voca"]["files"]["japanese.dic"]["md5_digest"])
			self.assertTrue(os.path.basename(st._index(key)["japanese.dic"]))

			# chibi-tts Japanese voice (no ".", uses "_") auto-detects ja_yomi and attaches reading/accent/yomi.json.
			chibi_json = write("chibi.json", json.dumps({
				"symbols": ["<pad>", "<bos>", "<eos>", "<sp>", "<unk>", "_", "?", "!", "a", "N", "cl", "ky", "ch", "ts"],
			}))
			with mock.patch.object(st, "_fetch_published", side_effect=lambda info: st._store_shared(write(os.path.basename(info["path"]), info["path"]))):
				key, cfg = st.import_voice([model, chibi_json], "ja")
			self.assertEqual("ja_yomi", cfg["tiny_voca"]["reader"])
			self.assertFalse(cfg["tiny_voca"]["stress"])
			self.assertEqual({"reading.onnx", "accent.onnx", "yomi.json"}, set(cfg["tiny_voca"]["files"]))
			self.assertEqual(cfg["phoneme_id_map"]["N"], cfg["phoneme_id_map"]["ɴ"])
			self.assertEqual([5], cfg["phoneme_id_map"]["."])
			self.assertEqual([5], cfg["phoneme_id_map"][","])

			# Separate vocoder.onnx reports unsupported cleanly even when vocoder.onnx is larger than model.onnx.
			voc = write("vocoder.onnx", onnx(("mel",), ("audio",)) + b"\x00" * 1024)
			with self.assertRaises(naturalImport.Problem) as ctx:
				st.import_voice([model, voc, settings], "en")
			self.assertEqual("unsupported", ctx.exception.code)
			self.assertIn("vocoder.onnx", str(ctx.exception))

			# Kitten: every voice of the .npz is a speaker, its table read at its own place.
			npz = io.BytesIO()
			head = b"{'descr': '<f4', 'fortran_order': False, 'shape': (3, 256), }\n"
			with zipfile.ZipFile(npz, "w") as z:
				for name, value in (("anna", 1.0), ("lukas", 2.0)):
					z.writestr(name + ".npy", b"\x93NUMPY\x01\x00" + struct.pack("<H", len(head)) + head + struct.pack("<f", value) * 768)
			kitten = write("kitten_tts_2_mini.onnx", onnx(("input_ids", "style", "speed"), ("waveform", "durations")))
			with self.assertRaises(ValueError):
				st.import_voice(kitten)
			key, cfg = st.import_voice([kitten, write("voices_de.npz", npz.getvalue())])
			self.assertEqual("de-kitten-imported", key)
			self.assertEqual({"anna": 0, "lukas": 1}, cfg["speaker_id_map"])
			with open(st.path(key, "style.bin"), "rb") as f:
				self.assertEqual(struct.pack("<f", 2.0), f.read()[3 * 1024:3 * 1024 + 4])
			old = write("kitten_tts_nano_v0_8.onnx", onnx(("input_ids", "style", "speed"), ("waveform", "duration")))
			with self.assertRaises(ValueError):
				st.import_voice([old, os.path.join(td, "voices_de.npz")])

			# A sherpa-onnx archive: tokens.txt and the model's metadata.
			mms = onnx(("x", "x_length", "noise_scale", "length_scale", "noise_scale_w"), ("y",), (("model_type", "vits"),
				("frontend", "characters"), ("add_blank", "1"), ("comment", "mms"), ("sample_rate", "16000"), ("language", "eng")))
			archive = os.path.join(td, "vits-mms-eng.tar.bz2")
			with tarfile.open(archive, "w:bz2") as tar:
				for name, data in (("vits-mms-eng/model.onnx", mms), ("vits-mms-eng/tokens.txt", b"_ 0\r\na 1\r\n  2\r\n")):
					info = tarfile.TarInfo(name)
					info.size = len(data)
					tar.addfile(info, io.BytesIO(data))
			key, cfg = st.import_voice(archive)
			self.assertEqual("en-mms-imported", key)
			self.assertEqual([2], cfg["phoneme_id_map"][" "])
			self.assertEqual(16000, cfg["audio"]["sample_rate"])

	def test_install_links_every_file_and_its_config(self):
		with tempfile.TemporaryDirectory() as td:
			st = naturalStore.Store(td)
			key = "te_IN-google-medium"
			st.ensure_runtime = lambda *a, **k: st.runtime

			def fetch(url, md5, size, progress, cancel, max_bytes=None, deadline=None):
				os.makedirs(st.shared_dir, exist_ok=True)
				path = os.path.join(st.shared_dir, md5)
				with open(path, "w", encoding="utf-8") as f:
					f.write('{"phoneme_type": "espeak"}' if url.endswith(".json") else "model")
				return path

			st._fetch = fetch
			st.install(key)
			self.assertTrue(st.is_installed(key))
			with open(st.config_path(key), encoding="utf-8") as f:
				self.assertEqual("espeak", json.load(f)["phoneme_type"])
			with open(st.path(key, "model.onnx"), encoding="utf-8") as f:
				self.assertEqual("model", f.read())

	def test_install_takes_companions_from_where_the_config_says(self):
		with tempfile.TemporaryDirectory() as td:
			st = naturalStore.Store(td)
			key = "en_US-kitten_vincent-medium"
			style = st.voices[key]["extra_files"]["style.bin"]
			hosted = "kitten-v2/en_US-kitten_vincent-medium.style.bin"
			st.ensure_runtime = lambda *a, **k: st.runtime
			urls = []

			def fetch(url, md5, size, progress, cancel, max_bytes=None, deadline=None):
				urls.append(url)
				os.makedirs(st.shared_dir, exist_ok=True)
				path = os.path.join(st.shared_dir, md5)
				with open(path, "w", encoding="utf-8") as f:
					json.dump({"kitten": {"files": {"style.bin": dict(style, path=hosted)}}}, f)
				return path

			st._fetch = fetch
			st.install(key)
			self.assertEqual(st.voices[key]["base_url"] + hosted, urls[-1])
			self.assertEqual(3, len(urls))
			self.assertTrue(os.path.isfile(st.path(key, "style.bin")))

	def test_indic_config_without_first_phone_reads(self):
		# As hosted for every language but Bengali.
		f = {"join": [], "canon": {}, "split": {}, "map": {}, "fix": {}}
		ids = {"^": [1], "$": [2], "<sp>": [3], "<unk>": [4], ".": [5], "a": [9], "k": [10]}
		tokens, nasal = natural.tiny_indic_ids("ka", f, ids)
		self.assertIn(10, tokens)
		self.assertIn(9, tokens)
		self.assertEqual(len(tokens), len(nasal))

	def test_clause_texts_end_at_word_boundaries(self):
		text = "Labas rytas, kaip sekasi? Viskas gerai."
		records = [["C", "0", "14", ""], ["S", "14", "27", ""], ["S", "27", "39", ""]]
		self.assertEqual(["Labas rytas, ", "kaip sekasi? ", "Viskas gerai."],
			natural._clause_texts(records, text))

	def test_unloading_keeps_phrases_on_disk_and_deleting_drops_them(self):
		with tempfile.TemporaryDirectory() as td:
			key = ("v", 0, 1.0, (1.0, 1.0), "a secret phrase")
			eng = make_engine(None, td)
			folder = os.path.join(td, "phraseCache")
			voice = type("V", (), {"close": lambda self: None, "session": None})

			def hear_twice():
				eng.voices["v"] = voice()
				eng.cache.put(key, PhraseCacheTests.FakeTensor([0.1, 0.2]), 22050)
				eng.cache.get(key)

			hear_twice()
			eng.unload(terminating=True)
			names = os.listdir(folder)
			self.assertEqual(1, len(names))
			with open(os.path.join(folder, names[0]), "rb") as f:
				self.assertNotIn(b"secret", f.read())
			# Switched on again: read back from disk, and new phrases are kept too.
			eng.revive()
			self.assertFalse(eng.cache._closed)
			self.assertIsNotNone(eng.cache.get(key))
			eng.unload("v")
			self.assertEqual([], os.listdir(folder))

	def test_tiny_voca_warm_up_renders(self):
		rendered = []

		class V(natural.TinyVocaVoice):
			def render(self, chunk, model_speed, end_mark="."):
				rendered.append(self.keys)

		config = type("C", (), {"ids": {"_": [0], "a": [3], "ab": [4]}, "speaker": 0, "dictionary": None, "voice_reader": None, "word_stress": None, "espeak_voice": "en-us"})()
		session = type("S", (), {"close": lambda self: None})
		opened = []

		def opener(nv, path, threads, optimized, fold):
			opened.append((optimized is None, fold))
			return session()

		with tempfile.TemporaryDirectory() as td:
			path = os.path.join(td, "model.onnx")
			for size in (10, V.unpacks_below):
				with open(path, "wb") as f:
					f.truncate(size)
				open(path + ".1.32.0.ort", "w").close()
				# As Engine.voice builds every voice: opener by name.
				V(None, config, lambda name: os.path.join(td, name), 1, opener=opener)
				self.assertEqual(size > 10, os.path.exists(path + ".1.32.0.ort"))
		self.assertEqual([["ab", "a"]] * 2, rendered)
		# A small model is unpacked once and needs no saved copy; a big one runs packed from its copy
		self.assertEqual([(True, True), (False, False)], opened)

	def test_remove_all_drops_imported_registrations(self):
		with tempfile.TemporaryDirectory() as td:
			st = naturalStore.Store(td)
			src = os.path.join(td, "src")
			os.makedirs(src)
			m_p = os.path.join(src, "xx_IN-local-medium.onnx")
			c_p = os.path.join(src, "xx_IN-local-medium.onnx.json")
			open(m_p, "wb").write(b"fake-onnx")
			with open(c_p, "w", encoding="utf-8") as f:
				json.dump({"phoneme_type": "text", "language": {"code": "xx_IN", "family": "xx"}, "phoneme_id_map": {}}, f)
			key, _cfg = st.import_voice([m_p, c_p])
			self.assertIn(key, st.voices)
			st.remove_all()
			self.assertNotIn(key, st.voices)
			self.assertNotIn("xx", st.languages)

	def test_remove_survives_nondict_files_json(self):
		with tempfile.TemporaryDirectory() as td:
			st = naturalStore.Store(td)
			for key, index in (("en_US-amy-medium", "[]"), ("en_US-hfc_female-medium", "{}")):
				folder = st.voice_dir(key)
				os.makedirs(folder)
				open(os.path.join(folder, "installed"), "w").close()
				with open(os.path.join(folder, "files.json"), "w", encoding="utf-8") as f:
					f.write(index)
			st.remove("en_US-hfc_female-medium")  # must not raise on the other's bad index
			self.assertFalse(os.path.exists(st.voice_dir("en_US-hfc_female-medium")))

	def _driver_stub(self, helper):
		import types
		mod, cmds, _ = helper._load_package_modules()
		drv = object.__new__(mod.SynthDriver)
		drv._naturalModule = natural
		drv._generation = 1
		drv._language = "en"
		drv._switchLanguages = True
		drv._voiceFor = lambda fam: "en_US-emma_f2-medium" if fam == "en" else None
		drv._readsLetters = lambda k: False
		drv._voiceSpeed = {}
		drv._style = "natural"
		drv._speaker = {}
		drv._failed = {}
		drv.pitch = 50
		drv.volume = 100
		drv._player = types.SimpleNamespace(
			samplesPerSec=22050, play=lambda *a, **k: None, real=types.SimpleNamespace(samplesPerSec=22050, feed=lambda *a, **k: None, idle=lambda: None),
			hold=False, bypass_optimizer=False)
		drv._onIndex = lambda i: None
		return mod, cmds, drv

	def test_failed_natural_voice_is_not_retried_per_entry(self):
		import types
		mod, _cmds, drv = self._driver_stub(DriverPlanAndPanelTests("_load_package_modules"))
		calls = []
		spoken = []

		def boom(*a, **k):
			calls.append(a)
			raise RuntimeError("no voice")
		drv._natural = types.SimpleNamespace(speak=boom, stop=lambda: None)
		noted = []
		drv._noteFailure = lambda key, error: noted.append((key, str(error)))
		drv._espeakSpeak = lambda ssml: spoken.append(ssml)
		drv._speakNatural("en_US-emma_f2-medium",
			[("text", "one", "<s1/>", (1.0, 1.0, 1.0)), ("text", "two", "<s2/>", (1.0, 1.0, 1.0))],
			lambda: False)
		self.assertEqual(1, len(calls))
		self.assertEqual([("en_US-emma_f2-medium", "no voice")], noted)
		self.assertEqual(["<s1/>", "<s2/>"], spoken)

	def test_is_speaking_cleared_when_stopped_before_espeak_part(self):
		mod, _cmds, drv = self._driver_stub(DriverPlanAndPanelTests("_load_package_modules"))
		plan = mod._Plan(0)  # stale generation
		plan.parts.append(["en_US-emma_f2-medium", [("text", "hi", "<s/>", (1.0, 1.0, 1.0))]])
		plan.parts.append("<ssml/>")
		mod._engine.isSpeaking = True
		drv._speakPlanLocked(plan)
		self.assertFalse(mod._engine.isSpeaking)

	def test_whitespace_attaches_across_prosody_change(self):
		mod, cmds, drv = self._driver_stub(DriverPlanAndPanelTests("_load_package_modules"))
		plan = drv._plan(["Hello", cmds.PitchCommand(50), " ", "world"])
		self.assertEqual(1, len(plan.parts))
		self.assertEqual(["Hello ", "world"], [e[1] for e in plan.parts[0][1] if e[0] == "text"])


if __name__ == "__main__":
	unittest.main()
