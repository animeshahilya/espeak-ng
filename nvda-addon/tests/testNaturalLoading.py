"""Offline tests for how natural voices load, install, update and clean up.

64-bit Python, no NVDA or network required:

	python tests/testNaturalLoading.py
"""

import contextlib
import hashlib
import json
import os
import re
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import testNaturalUnit as unit  # noqa: E402
from testNaturalUnit import make_engine, natural, naturalStore  # noqa: E402

sys.modules.setdefault("logHandler", types.SimpleNamespace(log=mock.Mock()))
import naturalUpdate  # noqa: E402

AMY, HFC = "en_US-amy-medium", "en_US-hfc_female-medium"


class FakeVoice:
	uses_noise = uses_style = False

	def __init__(self, key):
		self.config = types.SimpleNamespace(key=key, num_speakers=1, default_speaker=0, speaker=0)
		self.noise = (1.0, 1.0)
		self.session, self.closed = object(), 0

	def close(self):
		self.closed += 1


class LoadingTests(unittest.TestCase):
	def setUp(self):
		self.nv = types.SimpleNamespace(nv_speaking=lambda on: None, nv_stop=lambda: None)
		self.engine = make_engine(self.nv)
		self.gate = threading.Event()
		self.addCleanup(self.gate.set)
		self.opened = []
		self.spoken = []

		def open_voice(key):
			if key.startswith("slow"):
				self.gate.wait(5)
			if key == "broken":
				raise OSError("no model")
			self.opened.append(FakeVoice(key))
			return self.opened[-1]

		self.engine._open_voice = open_voice
		self.engine._speak = lambda voice, text, *a, **k: self.spoken.append((voice, text))

	def test_the_cpp_library_windows_may_lack_comes_with_the_addon(self):
		loaded = []

		def bare_windows(path):
			if path == "msvcp140_1.dll":
				raise OSError("not found")
			loaded.append(path)

		with mock.patch.object(natural.ctypes, "WinDLL", bare_windows):
			natural._load_cpp_library()
		self.assertEqual(4, len(loaded))
		self.assertTrue(os.path.isabs(loaded[3]) and loaded[3].endswith("msvcp140_1.dll"))

	def start_slow(self):
		load = self.engine.load("slow")
		while self.engine._loading is None:
			time.sleep(0.001)
		return load

	def speak(self, key, stopped=lambda: False, **k):
		self.engine.speak(key, "hello", 22050, 1, 1, 1, None, stopped, **k)

	def test_a_loaded_voice_speaks_while_another_loads(self):
		quick = self.engine.voice("quick")
		slow = self.engine.load("slow")
		self.speak("quick", wait=0)
		self.assertEqual([(quick, "hello")], self.spoken)
		self.assertFalse(slow.voice.done())

	def test_speech_waits_only_so_long_and_counts_from_the_request(self):
		t = time.monotonic()
		with self.assertRaises(natural.NotLoaded):
			self.speak("slow", wait=0.15)
		self.assertLess(time.monotonic() - t, 1)
		t = time.monotonic()
		with self.assertRaises(natural.NotLoaded):
			self.speak("slow", wait=0.15)
		self.assertLess(time.monotonic() - t, 0.1)
		self.gate.set()
		self.speak("slow")  # Listen: as long as it takes
		self.assertEqual(1, len(self.opened))
		self.assertEqual(1, len(self.spoken))

	def test_a_cancel_ends_the_wait(self):
		stop = threading.Event()
		threading.Timer(0.1, stop.set).start()
		with self.assertRaises(natural.Stopped):
			self.speak("slow", stopped=stop.is_set)

	def test_a_failed_load_reports_its_error_and_can_be_tried_again(self):
		for _ in range(2):
			with self.assertRaises(OSError):
				self.speak("broken")
		self.assertIsNotNone(self.engine.voice("quick"))

	def test_what_is_wanted_now_loads_before_what_waits(self):
		self.start_slow()
		self.engine.load("a")
		self.engine.load("b", first=True)
		self.gate.set()
		self.engine.load("a").voice.result(1)
		self.assertEqual(["slow", "b", "a"], [v.config.key for v in self.opened])

	def test_unloading_stops_a_load_in_progress(self):
		slow, waiting = self.start_slow(), self.engine.load("a")
		self.assertFalse(self.engine.unload(terminating=True))
		self.assertIsInstance(waiting.voice.exception(1), natural.NotLoaded)
		self.gate.set()
		self.assertIsInstance(slow.voice.exception(1), natural.NotLoaded)
		self.assertEqual({}, dict(self.engine.voices))
		self.assertEqual([1], [v.closed for v in self.opened])
		self.engine.revive()
		self.speak("a")

	def test_a_voice_deleted_while_it_speaks_closes_when_it_ends(self):
		def speaking(voice, *a, **k):
			self.assertTrue(self.engine.speaking("a"))
			self.assertFalse(self.engine.speaking("b"))
			self.assertFalse(self.engine.unload("a"))
			self.assertEqual(0, voice.closed)
		self.engine._speak = speaking
		self.speak("a")
		self.assertEqual(1, self.opened[0].closed)
		self.assertFalse(self.engine.speaking())

	def test_deleting_waits_for_a_voice_that_loads(self):
		slow = self.start_slow()
		threading.Timer(0.2, self.gate.set).start()
		self.engine.unload_and_wait()
		self.assertIsInstance(slow.voice.exception(1), natural.NotLoaded)
		self.assertEqual([1], [v.closed for v in self.opened])

	def test_deleting_gives_up_on_a_voice_that_never_closes(self):
		self.start_slow()
		with self.assertRaises(PermissionError):
			self.engine.unload_and_wait(seconds=0.1)
		self.gate.set()

	def test_reload_keeps_the_old_voice_until_the_new_one_is_ready(self):
		self.assertIsNone(self.engine.reload("slow"))  # not loaded: nothing to do
		self.gate.set()
		old = self.engine.voice("slow")
		self.gate.clear()
		load = self.engine.reload("slow")
		self.speak("slow", wait=0)
		self.assertIs(old, self.spoken[-1][0])
		self.gate.set()
		new = load.voice.result(1)
		self.speak("slow", wait=0)
		self.assertIs(new, self.spoken[-1][0])
		self.assertEqual((1, 0), (old.closed, new.closed))

	def test_a_broken_update_leaves_the_loaded_voice(self):
		old = self.engine.voice("a")
		self.engine._open_voice = mock.Mock(side_effect=OSError("bad"))
		with self.assertRaises(OSError):
			self.engine.reload("a").voice.result(1)
		self.speak("a", wait=0)
		self.assertIs(old, self.spoken[-1][0])

	def test_the_least_recently_used_voice_goes(self):
		for key in "abcd":
			self.engine.voice(key)
		self.engine.voice("a")
		self.engine.voice("e")
		self.assertEqual(["c", "d", "a", "e"], list(self.engine.voices))
		self.assertEqual([0, 1, 0, 0, 0], [v.closed for v in self.opened])


class Server:
	"""Every file of the catalog; down or slow when told."""

	def __init__(self, store):
		self.files, self.down, self.gate, self.asked = {}, False, None, []
		self.store = store
		store.ensure_runtime = lambda *a, **k: None
		store._fetch = self.fetch
		for key in (AMY, HFC):
			self.publish(key, "1")

	def publish(self, key, version):
		"""Give a voice other files in the catalog, as a new version of the add-on does."""
		files = {}
		for name in self.store.voices[key]["files"]:
			body = ("{}" if name.endswith(".json") else f"{key} {version}").encode()
			body += b" " * (int(version) if name.endswith(".json") else 0)
			files[name] = {"size_bytes": len(body), "md5_digest": hashlib.md5(body).hexdigest()}
			self.files[files[name]["md5_digest"]] = body
		self.store.voices[key] = dict(self.store.voices[key], files=files)

	def fetch(self, url, md5, size, progress, cancel, max_bytes=None):
		path = os.path.join(self.store.shared_dir, md5)
		if os.path.isfile(path):
			return path
		self.asked.append(md5)
		if self.gate:
			self.gate.wait(5)
		if self.down or (cancel and cancel.is_set()):
			raise OSError("offline")
		os.makedirs(self.store.shared_dir, exist_ok=True)
		with open(path, "wb") as f:
			f.write(self.files[md5])
		return path


class StoreTests(unittest.TestCase):
	def setUp(self):
		folder = tempfile.TemporaryDirectory()
		self.addCleanup(folder.cleanup)
		self.root = folder.name
		self.store = naturalStore.Store(self.root)
		self.server = Server(self.store)

	def model(self, key=AMY):
		with open(self.store.path(key, "model.onnx")) as f:
			return f.read()

	def old(self, *path):
		path = os.path.join(self.root, *path)
		os.makedirs(os.path.dirname(path), exist_ok=True)
		with open(path, "w") as f:
			f.write("x")
		os.utime(path, (time.time() - 7200,) * 2)
		return path

	def test_an_updated_voice_replaces_the_old_one_and_its_files(self):
		self.store.install(AMY)
		self.store.install(HFC)
		self.assertEqual([], self.store.outdated())
		self.server.publish(AMY, "2")
		self.assertEqual([AMY], self.store.outdated())
		self.store.update(AMY)
		self.assertEqual(f"{AMY} 2", self.model())
		self.assertEqual([], self.store.outdated())
		self.store.collect()
		used = {name for key in (AMY, HFC) for name in self.store._index(key).values()}
		self.assertEqual(used, set(os.listdir(self.store.shared_dir)))
		self.assertEqual(f"{HFC} 1", self.model(HFC))

	def test_a_changed_config_alone_counts_even_where_the_index_does_not_list_it(self):
		self.store.install(AMY)
		index = os.path.join(self.store.voice_dir(AMY), "files.json")
		with open(index) as f:
			files = json.load(f)
		del files["model.onnx.json"]  # as add-on 1.0 and 1.1 wrote it
		with open(index, "w") as f:
			json.dump(files, f)
		self.assertEqual([], self.store.outdated())
		with open(self.store.config_path(AMY), "a") as f:
			f.write(" ")
		self.assertEqual([AMY], self.store.outdated())

	def test_a_voice_whose_model_is_gone_is_fetched_again(self):
		self.store.install(AMY)
		os.remove(self.store.path(AMY, "model.onnx"))
		self.assertEqual([AMY], self.store.outdated())
		self.store.update(AMY)
		self.assertEqual(f"{AMY} 1", self.model())

	def test_a_failed_or_cancelled_update_keeps_the_voice(self):
		self.store.install(AMY)
		self.server.publish(AMY, "2")
		self.server.down = True
		with self.assertRaises(OSError):
			self.store.install(AMY)
		self.server.down = False
		cancel = threading.Event()
		cancel.set()
		with self.assertRaises(OSError):
			self.store.install(AMY, cancel=cancel)
		self.assertEqual(f"{AMY} 1", self.model())
		self.assertEqual([], os.listdir(self.store.incoming_dir))

	def test_a_voice_deleted_meanwhile_is_not_brought_back(self):
		self.store.update(AMY)
		self.assertEqual([], self.store.installed())

	def test_lists_do_not_wait_for_a_download(self):
		self.server.gate = threading.Event()
		t = threading.Thread(target=self.store.install, args=(AMY,), daemon=True)
		t.start()
		start = time.monotonic()
		self.assertIn("en", self.store.language_codes())
		self.assertIn(AMY, self.store.voice_keys("en"))
		self.store.outdated()
		self.assertLess(time.monotonic() - start, 1)
		self.assertTrue(t.is_alive())
		self.server.gate.set()
		t.join(5)
		self.assertTrue(self.store.is_installed(AMY))

	def test_tidy_clears_leftovers_and_keeps_what_is_used(self):
		self.store.install(AMY)
		model = os.path.basename(self.store.path(AMY, "model.onnx"))
		tag = naturalStore.ORT_VERSION
		keep = [self.old("shared", f"{model}.{tag}.ort"), self.old("shared", f"{model}.{tag}.enc.ort"),
			self.old("shared", f"{model}.{AMY}.speech-level"), self.old(f"onnxruntime-{tag}.dll"), self.old("settings.json")]
		fresh = self.old("shared", "0" * 32 + ".part")
		os.utime(fresh)  # another NVDA may be writing it
		gone = [self.old("shared", f"{model}.1.0.0.ort"), self.old("shared", "1" * 32 + ".part"),
			self.old("shared", "1" * 32), self.old("shared", "1" * 32 + f".{AMY}.speech-level"),
			self.old("onnxruntime-1.0.0.dll"), self.old("incoming", HFC, "model.onnx.json"),
			self.old("voices", HFC, "model.onnx.json")]
		self.store.tidy()
		self.assertEqual([], [p for p in [*keep, fresh] if not os.path.exists(p)])
		self.assertEqual([], [p for p in gone if os.path.exists(p)])
		self.assertEqual([AMY], os.listdir(self.store.voices_dir))
		self.assertEqual(f"{AMY} 1", self.model())

	def test_tidy_finishes_an_update_cut_short_between_its_two_moves(self):
		self.store.install(AMY)
		os.makedirs(self.store.incoming_dir, exist_ok=True)
		os.rename(self.store.voice_dir(AMY), os.path.join(self.store.incoming_dir, AMY + ".old"))
		self.store.tidy()
		self.assertEqual(f"{AMY} 1", self.model())

	def test_nothing_is_deleted_while_an_index_cannot_be_read(self):
		self.store.install(AMY)
		self.store.install(HFC)
		with open(os.path.join(self.store.voice_dir(HFC), "files.json"), "w") as f:
			f.write("{")
		before = os.listdir(self.store.shared_dir)
		self.store.tidy()
		self.assertEqual(before, os.listdir(self.store.shared_dir))

	def test_a_downloaded_voice_no_longer_in_the_catalog_stays(self):
		self.store.install(AMY)
		os.rename(self.store.voice_dir(AMY), self.store.voice_dir("en_US-gone-medium"))
		again = naturalStore.Store(self.root)
		self.assertEqual(["en_US-gone-medium"], again.installed())
		self.assertIn("en_US-gone-medium", again.voice_keys("en"))
		self.assertEqual([], again.outdated())
		again.remove("en_US-gone-medium")
		self.assertEqual([], os.listdir(self.store.shared_dir))
		self.assertNotIn("en_US-gone-medium", again.voice_keys("en"))

	def test_updater_retries_until_online_and_reports_each_voice(self):
		self.store.install(AMY)
		self.server.publish(AMY, "2")
		self.server.down = True
		changed = []
		updater = naturalUpdate.Updater(self.store, lambda key: changed.append((key, self.model())))
		with mock.patch.object(naturalUpdate, "RETRY_DELAY", 0.02):
			updater.start(delay=0)
			time.sleep(0.2)
			self.assertEqual([], changed)
			self.server.down = False
			updater._thread.join(5)
		self.assertFalse(updater._thread.is_alive())
		self.assertEqual([(AMY, f"{AMY} 2")], changed)
		self.assertEqual(2, len(os.listdir(self.store.shared_dir)))

	def test_updater_does_nothing_once_stopped(self):
		self.store.install(AMY)
		self.server.publish(AMY, "2")
		updater = naturalUpdate.Updater(self.store, self.fail)
		updater.start(delay=5)
		updater.stop()
		updater._thread.join(1)
		self.assertFalse(updater._thread.is_alive())
		self.assertEqual(f"{AMY} 1", self.model())


class DriverTests(unittest.TestCase):
	def setUp(self):
		self.mod, self.commands, _panel = unit.DriverPlanAndPanelTests("_load_package_modules")._load_package_modules()
		folder = tempfile.TemporaryDirectory()
		self.addCleanup(folder.cleanup)
		self.driver = d = object.__new__(self.mod.SynthDriver)
		d._naturalModule, d._store = natural, naturalStore.Store(folder.name)
		d._language, d._failed, d._configs, d._assigned, d._generation = "en", {}, {}, {}, 0
		d._natural = types.SimpleNamespace(KEEP=4, nv=mock.Mock(), stop=lambda: None,
			unpack_large=lambda on: None)

	def settings(self, data):
		with open(self.driver._settingsPath(), "w", encoding="utf-8") as f:
			json.dump(data, f)
		self.driver._loadNaturalSettings()
		return self.driver

	def test_a_damaged_settings_file_reads_as_defaults(self):
		for bad in ([], {}, [1], None, "x", 1.5):
			d = self.settings({name: bad for name in (
				"assigned", "style", "naturalSpeed", "switchingSensitivity", "scriptLanguages", "whenMixed",
				"voiceSpeed", "speaker", "hiddenEngines")} | {"assigned": {"en": bad}, "voiceSpeed": {AMY: bad}})
			self.assertEqual(("natural", 100, "words", {}, {}),
				(d._style, d._naturalSpeed, d._switchingSensitivity, d._assigned, d._voiceSpeed), bad)
			self.assertTrue(d._updateVoices)
		self.assertFalse(self.settings({"updateVoices": False})._updateVoices)

	def test_big_voices_are_unpacked_where_memory_allows_unless_chosen(self):
		for chosen, big, on in ((None, True, True), (None, False, False), ("x", False, False), (True, False, True), (False, True, False)):
			with mock.patch.object(natural, "plenty_of_memory", lambda big=big: big):
				self.assertIs(on, self.settings({"quickBigVoices": chosen})._quickBigVoices, (chosen, big))
		self.assertIsInstance(natural.plenty_of_memory(), bool)

	def test_the_choice_loads_big_tiny_voca_voices_anew(self):
		folder = tempfile.TemporaryDirectory()
		self.addCleanup(folder.cleanup)
		self.addCleanup(setattr, natural.TinyVocaVoice, "unpacks_below", natural.TinyVocaVoice.SMALL)
		engine, loads = object.__new__(natural.Engine), []
		engine.lock, engine.voices = threading.RLock(), {}
		engine.load = lambda key, again=False: loads.append((key, again))
		for key, size, kind in (("big", natural.TinyVocaVoice.SMALL, natural.TinyVocaVoice), ("small", 9, natural.TinyVocaVoice),
				("piper", natural.TinyVocaVoice.SMALL, natural.PiperVoice)):
			path = os.path.join(folder.name, key)
			with open(path, "wb") as f:
				f.truncate(size)
			engine.voices[key] = voice = object.__new__(kind)
			voice.session, voice.files = None, lambda name, path=path: path
		engine.unpack_large(False)  # as it is
		self.assertEqual([], loads)
		engine.unpack_large(True)
		engine.unpack_large(True)
		self.assertEqual([("big", True)], loads)
		self.assertEqual(float("inf"), natural.TinyVocaVoice.unpacks_below)

	def test_the_voice_of_nvdas_own_language_loads_first(self):
		loads = []
		d = self.driver
		d._naturalVoices, d._assigned = True, {"fr": "f", "de": "g", "en": "e"}
		d._store.is_installed = lambda key: True
		d._natural.load = lambda key: loads.append(key) or natural._Load(key)
		d.preload()
		self.assertEqual("e", loads[0])
		self.assertEqual({"e", "f", "g"}, set(loads))

	def test_espeak_reads_while_a_voice_loads_and_the_voice_does_not_rest(self):
		d, asked, read = self.driver, [], []

		def speak(*a, wait, **k):
			asked.append(wait)
			raise natural.NotLoaded

		d._natural.speak = speak
		d._player = types.SimpleNamespace(
			samplesPerSec=22050, play=lambda *a, **k: None, real=types.SimpleNamespace(samplesPerSec=22050, feed=lambda *a, **k: None), hold=False, bypass_optimizer=False)
		d._espeakSpeak, d._onIndex = read.append, lambda i: None
		d._voiceSpeed, d._speaker, d._style = {}, {}, "natural"
		mods = (1.0, 1.0, 1.0)
		d._speakNatural("v", [("text", "one", "<1/>", mods), ("text", "two", "<2/>", mods)], lambda: False)
		self.assertEqual(([self.mod._LOAD_WAIT], ["<1/>", "<2/>"], {}), (asked, read, d._failed))

	def test_nvda_finds_the_choices_of_every_setting(self):
		# NVDA asks for "available" + id.capitalize() + "s"; a wrong name breaks its whole Speech page.
		with open(self.mod.__file__, encoding="utf-8") as f:
			source = f.read()
		ids = re.findall(r"(?<!Boolean)(?<!Numeric)DriverSetting\(\s*\"(\w+)\"", source)
		self.assertEqual(["audioOptimizer"], ids)
		for name in ids:
			self.assertTrue(hasattr(self.mod.SynthDriver, f"_get_available{name.capitalize()}s"))

	def test_hinglish_works_in_32_bit_nvda_too(self):
		plain = object.__new__(self.mod.SynthDriver)  # there, nothing of the natural voices is loaded
		plain._language, plain._hinglish = "en", True
		self.assertRegex(plain._preprocessSequence(["mera naam kya hai"])[0], "[\u0900-\u097f]")

	def test_espeak_reads_kanji_as_kana(self):
		d, Lang = self.driver, self.mod.LangChangeCommand
		d._readKanji, d._language, d._store.kanji = True, "en", lambda: "dic"
		with mock.patch.object(natural, "kana", lambda nv, dictionary, text: f"<{text}>"):
			def said(*items):
				return [x.lang if isinstance(x, Lang) else x for x in d._preprocessSequence(items)]

			self.assertEqual([Lang("ja").lang, "<日本語>"], said(Lang("ja"), "日本語"))
			self.assertEqual(["Open", "ja", "< 設定を>", "en", " now"], said("Open 設定を now"))
			self.assertEqual(["中文"], said("中文"))  # no kana: Chinese
			self.assertEqual(["plain"], said("plain"))
			# A natural Japanese voice reads kanji itself.
			d._naturalVoices, d._voiceFor = True, lambda language: "ja_JP-voice" if language == "ja" else None
			self.assertEqual(["ja", "日本語"], said(Lang("ja"), "日本語"))
			d._naturalVoices, d._store.kanji = False, lambda: None  # not downloaded yet
			self.assertEqual(["ja", "日本語"], said(Lang("ja"), "日本語"))

	def test_the_kanji_dictionary_stays_while_it_is_wanted(self):
		with tempfile.TemporaryDirectory() as root:
			store = naturalStore.Store(root)
			os.makedirs(store.shared_dir)
			path = os.path.join(store.shared_dir, store.KANJI[1])
			for wanted in (True, False):
				open(path, "wb").close()
				store.keepKanji = wanted
				store.collect()
				self.assertEqual(wanted, os.path.exists(path))
			self.assertIsNone(store.kanji())
		entry = naturalStore.Store(root).voices["ja_JP-tiny_voca_f-medium"]
		info = entry["extra_files"]["japanese.dic"]
		self.assertEqual(naturalStore.Store.KANJI[1:], (info["md5_digest"], info["size_bytes"]))

	def test_an_updated_voice_is_read_again(self):
		d = self.driver
		d._configs[AMY], d._failed[AMY] = True, 1
		d._natural.reload = mock.Mock(return_value=None)
		d.voiceChanged(AMY, wait=True)
		self.assertEqual(({}, {}), (d._configs, d._failed))
		d._natural.reload.assert_called_once_with(AMY)


class ReadingVoice(FakeVoice):
	"""Renders a text in one chunk, when the test lets it."""
	streams = takes_end_mark = False
	pace = None

	def __init__(self, key):
		super().__init__(key)
		self.config.normal_speed_short_input = False
		self.config.sample_rate = 22050
		self.rendered, self.gate = [], threading.Event()
		self.gate.set()

	def stamp(self):
		return 0

	def target_speed(self, speed):
		return speed

	clamp_model_speed = target_speed

	def chunks(self, text):
		return [(text, True)]

	def render(self, chunk, speed):
		self.gate.wait(5)
		self.rendered.append((chunk, threading.get_ident()))


class AheadTests(unittest.TestCase):
	"""The start of the next text, rendered while the one before it plays."""

	def setUp(self):
		self.engine = make_engine(types.SimpleNamespace(nv_speaking=lambda on: None, nv_stop=lambda: None))
		self.voice = self.engine.voices["v"] = ReadingVoice("v")
		self.addCleanup(self.voice.gate.set)

	def prepare(self, text="next", speed=1.0, stopped=lambda: False, key="v"):
		self.engine.prepare(lambda: (key, text, speed, (1.0, 1.0), None, False), stopped)

	def key(self, text="next", speed=1.0):
		return natural._Reading(self.engine, self.voice, text, speed).key(text, ".")

	def settle(self):
		self.engine._executor().submit(lambda: None).result(5)

	def test_the_next_text_is_rendered_once_on_the_render_thread(self):
		self.prepare()
		self.prepare("later")  # one at a time
		self.engine.prepared(self.key())
		self.assertEqual(["next"], [c for c, _t in self.voice.rendered])
		self.assertNotEqual(threading.get_ident(), self.voice.rendered[0][1])
		self.assertIsNone(self.engine._ahead)

	def test_another_text_or_speed_than_expected_drops_it(self):
		self.voice.gate.clear()
		for key in (self.key("other"), self.key(speed=2.0)):
			self.prepare()
			self.assertIsNone(self.engine.prepared(key))  # at once, although it still renders
			self.assertIsNone(self.engine._ahead)

	def test_it_waits_until_it_is_needed(self):
		self.voice.pace = 0.001
		self.engine.plays_until = time.monotonic() + 60
		self.prepare()
		time.sleep(0.12)
		self.assertEqual([], self.voice.rendered)
		self.engine.prepared(self.key())  # its turn came early
		self.assertEqual(1, len(self.voice.rendered))

	def test_a_stop_before_it_starts_renders_nothing(self):
		self.voice.pace = 0.001
		self.engine.plays_until = time.monotonic() + 60
		stop = threading.Event()
		self.prepare(stopped=stop.is_set)
		stop.set()
		self.settle()
		self.assertIsNone(self.engine.prepared(self.key()))
		self.assertEqual([], self.voice.rendered)

	def test_a_voice_is_not_closed_while_it_renders_ahead(self):
		self.voice.gate.clear()
		self.prepare()
		self.assertFalse(self.engine._close(self.engine.voices.pop("v")))
		self.assertEqual(0, self.voice.closed)
		self.voice.gate.set()
		self.settle()
		self.assertEqual(1, self.voice.closed)
		self.assertEqual({}, self.engine._preparing)

	def test_nothing_is_rendered_ahead_without_its_voice_or_with_another_speaker(self):
		self.prepare(key="not loaded")
		self.assertIsNone(self.engine._ahead)
		self.voice.config.num_speakers = 2
		self.engine._speaking = self.voice
		self.engine.prepare(lambda: ("v", "next", 1.0, (1.0, 1.0), 1, False), lambda: False)
		self.assertIsNone(self.engine._ahead)
		self.assertEqual(0, self.voice.config.speaker)

	def test_a_fault_ahead_is_left_to_the_speech_itself(self):
		self.voice.render = mock.Mock(side_effect=OSError("broken"))
		self.prepare()
		self.assertIsNone(self.engine.prepared(self.key()))
		self.voice.chunks = mock.Mock(side_effect=OSError("broken"))
		self.prepare()
		self.assertIsNone(self.engine._ahead)
		self.assertEqual({}, self.engine._preparing)


if __name__ == "__main__":
	with contextlib.suppress(AttributeError):
		sys.stdout.reconfigure(encoding="utf-8")
	unittest.main()
