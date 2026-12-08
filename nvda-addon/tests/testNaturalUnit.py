"""Offline unit tests for eSpeak NG Advanced's NVDA natural-voice helpers.

64-bit Python, no NVDA or network required:

	python tests/testNaturalUnit.py
"""

import json
import os
import sys
import tempfile
import threading
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
PACKAGE = os.path.join(os.path.dirname(HERE), "addon", "synthDrivers", "espeakAdvanced")
sys.path.insert(0, PACKAGE)

import natural  # noqa: E402
import naturalStore  # noqa: E402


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
		self.assertEqual([("he", "שלום "), ("en", "world")], natural.script_runs("שלום world", "he"))
		self.assertEqual([("th", "สวัสดี "), ("en", "OK")], natural.script_runs("สวัสดี OK", "th"))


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
				json.dump({"audio": {"sample_rate": 22050, "hop_length": 512}, "phoneme_type": "espeak"}, f)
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
		"""Same cases and ids as Android's TinyVocaTest (Russian M, French F, Arabic): own replace map,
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
		}
		for (key, name), items in cases.items():
			config = natural.Config(key, os.path.join(res, name))
			self.assertEqual({}, config.fallback)
			voice = natural.TinyVocaVoice.__new__(natural.TinyVocaVoice)
			voice.config = config
			voice.keys = sorted((k for k in config.ids if not k.startswith("<") and k not in "_^$"), key=len, reverse=True)
			for ipa, packed in items:
				tokens, stress = voice.ids(ipa)
				self.assertEqual(packed, [t | s << 16 for t, s in zip(tokens, stress)], ipa)

	def test_tiny_indic_ids_match_android(self):
		"""The RL10x Indic front end gives Android's TinyIndicTest ids for its 200 cases."""
		res = os.path.join(os.path.dirname(os.path.dirname(HERE)), "android", "test", "resources")
		config = natural.Config("hi_IN-tiny_voca_indic-medium", os.path.join(res, "tiny_voca_indic_hi.onnx.json"))
		self.assertIsNotNone(config.indic)
		n = 0
		with open(os.path.join(res, "tiny_indic_cases.tsv"), encoding="utf-8") as f:
			for line in f:
				if line.startswith("#"):
					continue
				lang, ipa, packed = line.rstrip("\n").split("\t")
				tokens, nasal = natural.tiny_indic_ids(ipa, config.indic, config.ids)
				self.assertEqual([int(x) for x in packed.split()], [t | m << 16 for t, m in zip(tokens, nasal)], lang + " " + ipa)
				n += 1
		self.assertEqual(200, n)

	def test_store_catalog_new_voices_and_extra_files(self):
		with tempfile.TemporaryDirectory() as d:
			store = naturalStore.Store(d)
			self.assertEqual("Assamese", store.language_name("as"))
			self.assertEqual(58, len(store.languages))
			self.assertEqual(150, len(store.voices))
			self.assertEqual(["af_ZA-google-medium"], store.languages["af"])
			self.assertEqual(["ku_TR-berfin_renas-medium"], store.languages["ku"])
			self.assertEqual("ar_JO-tiny_voca_assistant_f-medium", store.languages["ar"][0])
			self.assertEqual("si_LK-google-medium", store.languages["si"][0])
			self.assertIn("speaker_7.mp3", store.voices["af_ZA-google-medium"]["sample_url"])
			self.assertIn("speaker_1.mp3", store.voices["ku_TR-berfin_renas-medium"]["sample_url"])
			pocket = next((k for k, v in store.voices.items() if v.get("extra_files") and "pocket" in k), None)
			self.assertIsNotNone(pocket)
			entry = store.voices[pocket]
			files_sum = sum(i["size_bytes"] for i in entry["files"].values())
			extras_sum = sum(i["size_bytes"] for i in entry["extra_files"].values())
			expected = files_sum + extras_sum + naturalStore.ORT_SIZE
			self.assertEqual(expected, store.download_bytes(pocket))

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
		nv.nv_treble_cut(low, n, 22050)
		nv.nv_treble_cut(high, n, 22050)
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
		off_p = phon("sneltoets")
		dll.espeak_SetParameter(8, 2, 0)
		on_p = phon("sneltoets")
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


if __name__ == "__main__":
	unittest.main()
