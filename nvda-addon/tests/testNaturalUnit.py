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
		self.assertAlmostEqual(-0.173, natural.Config("ru_RU-tiny_vanya_f-medium", os.path.join(res, "tiny_vanya_f.onnx.json")).pitch_offset, places=6)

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
			self.assertEqual(60, len(store.languages))
			self.assertEqual(169, len(store.voices))
			self.assertIn("en_US-emma_f2-medium", store.languages["en"])
			self.assertIn("en_US-emma_m2-medium", store.languages["en"])
			self.assertIn("ru_RU-emma-medium", store.languages["ru"])
			self.assertEqual(["af_ZA-google-medium"], store.languages["af"])
			self.assertEqual(["ku_TR-berfin_renas-medium"], store.languages["ku"])
			self.assertEqual(["ckb_IQ-vekol-medium"], store.languages["ckb"])
			self.assertEqual(["uz_UZ-cv30fd02-medium"], store.languages["uz"])
			self.assertEqual("sw_KE-tiny_voca_f-medium", store.languages["sw"][0])
			self.assertIn("pt_BR-paradee_alex-medium", store.languages["pt"])
			self.assertIn("pt_PT-tiny_voca_m02-medium", store.languages["pt"])
			self.assertIn("ta_IN-paradee_siddhant-medium", store.languages["ta"])
			self.assertIn("tr_TR-tiny_voca_f-medium", store.languages["tr"])
			self.assertEqual("ru_RU-tiny_vanya_f-medium", store.languages["ru"][0])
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
		self.assertAlmostEqual(0.1, cache.get(key).buf[0], places=6)
		self.assertEqual((2, 1), (cache.hits, cache.misses))

	def test_long_chunks_are_not_kept_and_old_ones_go_first(self):
		cache = natural.PhraseCache()
		cache.put(("v", 0, 1.0, (1, 1), "long"), self.FakeTensor([0.0] * 400), 100)  # 4 s at 100 Hz
		self.assertIsNone(cache.get(("v", 0, 1.0, (1, 1), "long")))
		cache.MAX_BYTES = 4 * 250
		for i in range(3):
			cache.put(("v", 0, 1.0, (1, 1), str(i)), self.FakeTensor([0.0] * 100), 100)
		self.assertIsNone(cache.get(("v", 0, 1.0, (1, 1), "0")))
		self.assertIsNotNone(cache.get(("v", 0, 1.0, (1, 1), "2")))
		cache.put(("w", 0, 1.0, (1, 1), "x"), self.FakeTensor([0.0] * 10), 100)
		cache.forget("v")
		self.assertEqual([("w", 0, 1.0, (1, 1), "x")], list(cache.entries))
		self.assertEqual(40, cache.size)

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

		class LangChangeCommand:
			def __init__(self, lang=None):
				self.lang = lang

		commands = types.ModuleType("speech.commands")
		commands.BreakCommand = BreakCommand
		commands.CharacterModeCommand = CharacterModeCommand
		commands.IndexCommand = IndexCommand
		commands.LangChangeCommand = LangChangeCommand
		commands.PitchCommand = PitchCommand
		commands.RateCommand = RateCommand
		commands.VolumeCommand = VolumeCommand
		speech_mod = types.ModuleType("speech")
		speech_mod.commands = commands

		addonHandler = types.ModuleType("addonHandler")
		addonHandler.initTranslation = lambda: None
		logHandler = types.ModuleType("logHandler")
		logHandler.log = types.SimpleNamespace(error=lambda *a, **k: None, warning=lambda *a, **k: None, info=lambda *a, **k: None)
		driverSetting = types.ModuleType("autoSettingsUtils.driverSetting")
		driverSetting.BooleanDriverSetting = lambda *a, **k: object()
		autoSettings = types.ModuleType("autoSettingsUtils")
		autoSettings.driverSetting = driverSetting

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
				"speak": lambda s: None,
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
		gui_mod = types.ModuleType("gui")
		gui_mod.guiHelper = types.SimpleNamespace()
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
			"synthDrivers": synthDrivers,
			"synthDrivers._espeak": nvda_engine,
			"synthDrivers.espeak": nvda_driver,
			"wx": wx_mod,
			"gui": gui_mod,
			"gui.guiHelper": gui_mod.guiHelper,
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
		drv._player = types.SimpleNamespace(real=types.SimpleNamespace(samplesPerSec=22050, feed=lambda *a, **k: None), hold=False)
		calls = []
		drv._natural = types.SimpleNamespace(speak=lambda key, val, outRate, spd, pit, vol, *a: calls.append((key, val, spd, pit, vol)))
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
		eng = natural.Engine.__new__(natural.Engine)
		eng.nv = fake_nv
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
		tv.keys = sorted((k for k in tv_cfg.ids if not k.startswith("<") and k not in "_^$"), key=len, reverse=True)

		tv_in = natural.TinyVocaVoice.__new__(natural.TinyVocaVoice)
		tv_in.config, tv_in.session, tv_in.nv = indic_cfg, FakeSession(), None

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
			self.assertEqual(4, len(run_calls))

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
		drv._player = types.SimpleNamespace(real=types.SimpleNamespace(samplesPerSec=22050), hold=False)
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
		drv._player = types.SimpleNamespace(real=types.SimpleNamespace(samplesPerSec=22050), hold=False)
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

	def test_per_speaker_levels_edge_fades_soft_limiter_and_prefetch(self):
		import ctypes, threading
		v = natural.Voice.__new__(natural.Voice)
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

		# _soft_limit keeps values below knee / gain untouched and bends spikes cleanly < 1.0 / gain.
		samples = (ctypes.c_float * 4)(0.1, 0.5, -0.5, 0.05)
		natural._soft_limit(ctypes.addressof(samples), 4, 4.0)
		self.assertAlmostEqual(0.1, samples[0], places=6)
		self.assertTrue(0.7 < samples[1] * 4.0 < 1.0)
		self.assertTrue(0.7 < -samples[2] * 4.0 < 1.0)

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

		def fake_trim(ptr, count, thresh, margin, start, end):
			start._obj.value = 0
			end._obj.value = count

		def fake_level(ptr, count, rms, peak):
			rms._obj.value = 0.15
			peak._obj.value = 0.3

		fake_nv = type("FakeNv", (), {
			"nv_sonic_open": staticmethod(lambda rate, spd, pit, ratio, vol: 1),
			"nv_sonic_close": staticmethod(lambda h: None),
			"nv_sonic_volume": staticmethod(lambda h, v: None),
			"nv_trim": staticmethod(fake_trim),
			"nv_level": staticmethod(fake_level),
			"nv_sonic_process": staticmethod(sonic_process),
			"nv_stop": staticmethod(lambda: None),
		})()

		eng = natural.Engine.__new__(natural.Engine)
		eng.nv = fake_nv
		eng.lock = threading.RLock()
		eng.cache = natural.PhraseCache()
		eng.voices = {}
		eng._pending_close = set()
		eng.busy = None
		eng._pool = None

		voice = natural.PiperVoice.__new__(natural.PiperVoice)
		voice.config = type("Cfg", (), {
			"key": "en_US-emma_f2-medium", "sample_rate": 22050, "speaker": 0,
			"hissy": False, "normal_speed_short_input": False,
		})()
		voice.noise = (1.0, 1.0)
		voice.chunks = lambda text: [("first", True), ("second", True)]
		voice.render = lambda chunk, spd: (rendered_on.append((chunk, threading.get_ident())) or FakeTensor([0.1] * 200))

		eng._speak(voice, "hello", 22050, 1.0, 1.0, 1.0, fed_chunks.append, lambda: False)
		# Expect: first PCM (2 bytes), inter-chunk pause (2 * int(22050 * 0.12)), second PCM (2 bytes). No trailing pause!
		expected_pause = bytes(2 * int(22050 * 0.12))
		self.assertEqual([b"\x64\x00", expected_pause, b"\x64\x00"], fed_chunks)
		self.assertEqual(["first", "second"], [c for c, _t in rendered_on])
		self.assertNotEqual(threading.get_ident(), rendered_on[1][1])

		# Single-chunk utterance must emit zero pause bytes.
		fed_chunks.clear()
		voice.chunks = lambda text: [("solo", True)]
		eng._speak(voice, "solo", 22050, 1.0, 1.0, 1.0, fed_chunks.append, lambda: False)
		self.assertEqual([b"\x64\x00"], fed_chunks)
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

		# Frame-power trim with hissy quiet-start skips 200 ms of low noise (-22 dB relative to 1.0) before loud speech.
		rate = 10000  # 10 ms frame = 100 samples
		samples = [0.0] * 1000 + [0.08] * 2000 + [1.0] * 2000 + [0.0] * 1000
		buf = (ctypes.c_float * len(samples))(*samples)
		s, e = ctypes.c_int(), ctypes.c_int()
		nv.nv_trim_speech(buf, len(samples), rate, 0, ctypes.byref(s), ctypes.byref(e))
		nv.nv_trim_speech(buf, len(samples), rate, 1, ctypes.byref(ctypes.c_int()), ctypes.byref(e))
		hs = ctypes.c_int()
		nv.nv_trim_speech(buf, len(samples), rate, 1, ctypes.byref(hs), ctypes.byref(e))
		self.assertLess(s.value, 1000)
		self.assertGreaterEqual(hs.value, 2600)
		self.assertLessEqual(hs.value, 3000)

		# nv_cut_pauses compacts a 600 ms silent gap between two 200 ms bursts down to ~250 ms.
		pbuf = (ctypes.c_float * (2000 + 6000 + 2000))(*([1.0] * 2000 + [0.0] * 6000 + [1.0] * 2000))
		new_n = nv.nv_cut_pauses(pbuf, len(pbuf), rate, 250)
		self.assertLess(new_n, len(pbuf))
		self.assertLessEqual(abs(new_n - 6500), 150)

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

		eng = natural.Engine.__new__(natural.Engine)
		eng.lock = threading.RLock()
		eng.nv = type("Nv", (), {"nv_ort_load": staticmethod(lambda *a: 0), "nv_stop": staticmethod(lambda: None)})()
		eng.store = type("Store", (), {"runtime": "ort.dll", "root": None})()
		eng.voices = natural.OrderedDict()
		eng.runtime_loaded = True
		eng.busy = None
		eng._pending_close = set()
		eng._terminated = False
		eng.threads = 1
		eng.cache = natural.PhraseCache()
		eng._pool = None
		eng._sessions = {}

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
		drv._player = type("P", (), {"real": type("R", (), {"samplesPerSec": 22050, "feed": lambda *a, **k: None})(), "hold": False})()
		drv._onIndex = lambda i: None
		seen_cont = []
		drv._natural = type("Nat", (), {
			"speak": staticmethod(lambda key, val, outRate, spd, pit, vol, *a: seen_cont.append((val, len(a) > 4 and bool(a[4]))))
		})()
		mod._engine.getParameter = lambda p, c=1: 175
		plan = drv._plan(["Look at ", cmds.PitchCommand(offset=30), "THAT"])
		drv._speakNatural(plan.parts[0][0], plan.parts[0][1], lambda: False)
		self.assertEqual([("Look at ", True), ("THAT", False)], seen_cont)


if __name__ == "__main__":
	unittest.main()
